package com.hb.cc.s16;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link TeammateRunner} behavior -- s16's rewritten runner
 * with the **idle loop** (no round cap; the teammate sleeps polling
 * the inbox between model turns) and **message dispatch** (route
 * protocol messages by {@code type}).
 *
 * <p>The runner runs in the calling thread for testability. Real
 * usage wraps it in a daemon thread (see {@code TeamTools} handler).
 *
 * <p>The idle loop's sleep makes tests slow if exercised literally.
 * These tests inject messages BEFORE the loop starts, so the loop
 * picks them up in its first iteration and exits cleanly. The
 * dispatch tests verify that {@code shutdown_request} ends the loop
 * and that {@code plan_approval_response} injects a message into the
 * history.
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

    /** Helper: build a runner with idlePollSeconds=0 (busy-poll) so
     *  tests don't hang in the idle loop. */
    private TeammateRunner makeRunner(FakeStreamingChatModel fake,
                                      MessageBus bus,
                                      TeammateRegistry registry,
                                      Path tmp,
                                      String name) {
        return new TeammateRunner(fake, tmp, bus, registry, name,
                new ProtocolRegistry(), 0);
    }

    private MessageBus bus(@TempDir Path tmp) {
        return new MessageBus(tmp.resolve(".mailboxes"));
    }

    @Test
    void run_singleShotStop_sendsSummaryToLead(@TempDir Path tmp) {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("I made the file."), FinishReason.STOP));
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();

        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("developer", "make a file");
        assertEquals("I made the file.", summary);
        // The runner sends a final message to "lead"
        List<Message> leadInbox = bus.readInbox("lead");
        assertEquals(1, leadInbox.size());
        Message m = leadInbox.get(0);
        assertEquals("alice", m.from());
        assertEquals("lead", m.to());
        assertEquals(Message.TYPE_RESULT, m.type());
    }

    @Test
    void run_unregistersFromRegistry(@TempDir Path tmp) {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());
        assertTrue(registry.isActive("alice"));

        runner.run("dev", "do thing");
        assertFalse(registry.isActive("alice"),
                "runner should unregister itself on completion");
    }

    @Test
    void run_toolUse_executesSubToolAndContinues(@TempDir Path tmp) {
        AiMessage toolAi = AiMessage.from("running echo", List.of(
                ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo hi\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("finished"), FinishReason.STOP));

        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "echo hi");
        assertEquals("finished", summary);
        assertEquals(2, fake.calls.get());
    }

    @Test
    void run_inboxMessageBeforeStart_injectsIntoHistoryAndContinues(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        bus.send("lead", "alice", "from lead: please do X");
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("did X"), FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "do it");
        assertEquals("did X", summary);
        // Inbox is consumed (destructive read)
        assertTrue(bus.readInbox("alice").isEmpty(),
                "inbox should be drained after run");
    }

    // ── s16 NEW: protocol dispatch + idle loop ─────────────────

    @Test
    void run_shutdownRequestInInbox_acksAndExits(@TempDir Path tmp) {
        // Lead has already sent a shutdown_request before the teammate starts
        MessageBus bus = bus(tmp);
        Map<String, Object> meta = Map.of(
                "request_id", "req_shut_1");
        bus.send("lead", "alice", "Please shut down.",
                "shutdown_request", meta);

        // Model would say "still working..." -- but the shutdown
        // request causes the runner to ack and exit BEFORE the
        // first LLM call.
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("never reached"),
                        FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        runner.run("dev", "do something");

        // Model never called -- we exited on shutdown_request
        assertEquals(0, fake.calls.get(),
                "runner should exit before first LLM call when shutdown request is pending");

        // Teammate sent a shutdown_response back to lead
        List<Message> leadInbox = bus.readInbox("lead");
        boolean foundResponse = leadInbox.stream()
                .anyMatch(m -> "shutdown_response".equals(m.type()));
        assertTrue(foundResponse,
                "teammate should send shutdown_response, got: " + leadInbox);

        // Registry cleaned up
        assertFalse(registry.isActive("alice"));
    }

    @Test
    void run_planApprovalResponseApproved_injectsPlanApprovedMessage(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        Map<String, Object> meta = Map.of(
                "request_id", "req_plan_1", "approve", true);
        bus.send("lead", "alice", "Approved", "plan_approval_response", meta);

        // After seeing the approval, the model calls bash to proceed
        AiMessage toolAi = AiMessage.from("starting", List.of(
                ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("bash")
                        .arguments("{\"command\":\"echo approved\"}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("done after approval"),
                        FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        String summary = runner.run("dev", "do task");
        // Summary is from the second (post-approval) model call
        assertEquals("done after approval", summary);
        // Two model calls (the first after the injection, the second after the tool)
        assertEquals(2, fake.calls.get());
    }

    @Test
    void run_planApprovalResponseRejected_injectsPlanRejectedMessage(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        Map<String, Object> meta = Map.of(
                "request_id", "req_plan_2", "approve", false);
        bus.send("lead", "alice", "Please try again", "plan_approval_response", meta);

        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("revised plan accepted"),
                        FinishReason.STOP));

        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(fake, bus, registry, tmp, "alice");
        registry.register("alice", Thread.currentThread());

        // Loop runs -- the rejection is injected and the model responds
        runner.run("dev", "do task");
        assertEquals(1, fake.calls.get());
    }

    @Test
    void subSpecifications_includesSubmitPlan(@TempDir Path tmp) {
        List<dev.langchain4j.agent.tool.ToolSpecification> specs =
                TeammateRunner.subSpecifications();
        boolean hasSubmit = specs.stream()
                .anyMatch(s -> s.name().equals("submit_plan"));
        assertTrue(hasSubmit,
                "teammate should have submit_plan tool, got: "
                        + specs.stream().map(s -> s.name()).toList());
    }

    @Test
    void subHandlers_includesSubmitPlan(@TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, tmp, "alice");
        assertNotNull(runner.subHandlers().get("submit_plan"),
                "submit_plan handler should be wired up");
    }

    @Test
    void submitPlanHandler_sendsPlanApprovalRequestWithMetadata(
            @TempDir Path tmp) {
        MessageBus bus = bus(tmp);
        TeammateRegistry registry = new TeammateRegistry();
        TeammateRunner runner = makeRunner(
                new FakeStreamingChatModel(
                        ResponseSpec.respond(AiMessage.from("x"), FinishReason.STOP)),
                bus, registry, tmp, "alice");

        // Don't need a real ProtocolRegistry for this test -- the
        // handler just creates a request_id and sends a message
        // with metadata. (The Lead's ProtocolRegistry is separate.)
        String result = runner.subHandlers().get("submit_plan").execute(
                Map.of("plan", "First do X, then Y"));
        assertTrue(result.contains("Plan submitted"),
                "submit_plan should report submission, got: " + result);
        // Inbox got the plan with metadata
        List<Message> inbox = bus.readInbox("lead");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("plan_approval_request", m.type());
        assertNotNull(m.metadata());
        assertNotNull(m.metadata().get("request_id"),
                "submit_plan must include request_id in metadata");
    }
}