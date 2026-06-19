package com.hb.cc.s15;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link TeammateRunner} behavior -- a 10-round sub-agent loop
 * that runs in the calling thread, sends a summary to Lead via the
 * {@link MessageBus} when done, and unregisters from the
 * {@link TeammateRegistry}.
 */
class TeammateRunnerTest {

    private record ResponseSpec(AiMessage aiMessage, FinishReason finishReason) {
        static ResponseSpec respond(AiMessage msg, FinishReason reason) {
            return new ResponseSpec(msg, reason);
        }
    }

    private static final class FakeStreamingChatModel implements StreamingChatModel {
        final List<ResponseSpec> script;
        final AtomicInteger calls = new AtomicInteger();

        FakeStreamingChatModel(ResponseSpec... script) {
            this.script = new ArrayList<>(List.of(script));
        }

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            int i = calls.getAndIncrement();
            ResponseSpec spec = i < script.size() ? script.get(i) : script.get(script.size() - 1);
            ChatResponse response = ChatResponse.builder()
                    .aiMessage(spec.aiMessage)
                    .finishReason(spec.finishReason)
                    .tokenUsage(new TokenUsage(0, 0))
                    .build();
            handler.onCompleteResponse(response);
        }
    }

    @Test
    void run_singleShotStop_sendsSummaryToLead(@TempDir Path tmp) {
        // Teammate gets one model call, returns STOP, sends summary to "lead"
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("I made the file."), FinishReason.STOP));
        MessageBus bus = new MessageBus(tmp);
        TeammateRegistry registry = new TeammateRegistry();

        TeammateRunner runner = new TeammateRunner(fake, tmp, bus, registry, "alice", 10);
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("developer", "make a file");
        assertEquals("I made the file.", summary);
        assertEquals(1, fake.calls.get());
        // The runner sends a final message to "lead"
        List<Message> leadInbox = bus.readInbox("lead");
        assertEquals(1, leadInbox.size());
        Message m = leadInbox.get(0);
        assertEquals("alice", m.from());
        assertEquals("lead", m.to());
        assertEquals("I made the file.", m.content());
    }

    @Test
    void run_stopsAfterMaxRounds_evenIfModelStillWantsTools(@TempDir Path tmp) {
        // Model returns tool_use 5 times, then we should stop after maxRounds=3
        AiMessage toolAi = AiMessage.from("running", List.of(
                ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo hi\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION));

        MessageBus bus = new MessageBus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = new TeammateRunner(fake, tmp, bus, registry, "alice", 3);
        registry.register("alice", Thread.currentThread());

        runner.run("dev", "loop");
        // The fake model returns the same spec on each call, so calls should
        // stop at maxRounds=3 (the 4th call is never made).
        assertEquals(3, fake.calls.get(),
                "runner should stop after maxRounds, got calls: " + fake.calls.get());
    }

    @Test
    void run_unregistersFromRegistry(@TempDir Path tmp) {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));
        MessageBus bus = new MessageBus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = new TeammateRunner(fake, tmp, bus, registry, "alice", 10);
        registry.register("alice", Thread.currentThread());
        assertTrue(registry.isActive("alice"));

        runner.run("dev", "do thing");
        assertTrue(!registry.isActive("alice"),
                "runner should unregister itself on completion");
    }

    @Test
    void run_toolUse_executesSubToolAndContinues(@TempDir Path tmp) {
        // First call: tool_use (bash echo hi), second call: STOP
        AiMessage toolAi = AiMessage.from("running echo", List.of(
                ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo hi\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("finished"), FinishReason.STOP));

        MessageBus bus = new MessageBus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = new TeammateRunner(fake, tmp, bus, registry, "alice", 10);
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "echo hi");
        assertEquals("finished", summary);
        assertEquals(2, fake.calls.get());
    }

    @Test
    void run_readsInboxBetweenRounds_injectsMessages(@TempDir Path tmp) {
        // Pre-populate alice's inbox, then have the model run
        MessageBus bus = new MessageBus(tmp);
        bus.send("lead", "alice", "from lead: please do X");
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("did X"), FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = new TeammateRunner(fake, tmp, bus, registry, "alice", 10);
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "do it");
        // The first call should have included the inbox message
        // (we don't assert on the actual request content, but the summary is set)
        assertEquals("did X", summary);
        // Inbox is consumed (destructive read)
        assertTrue(bus.readInbox("alice").isEmpty(),
                "inbox should be drained after run");
    }
}
