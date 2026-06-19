package com.hb.cc.s12;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Smoke test for the simplified s12 {@link AgentLoop}.
 *
 * <p>The s12 loop drops s11's recovery (no escalation, no reactive
 * compact, no retry). We just verify that:
 * <ul>
 *   <li>happy path: one model call, history grows by 1, return the ai message</li>
 *   <li>tool use: model returns TOOL_EXECUTION, tool result is appended,
 *       second model call returns STOP, history grows by 3</li>
 *   <li>streaming error: loop appends a [Error] ai message and returns</li>
 * </ul>
 */
class AgentLoopTest {

    private static final Path WORKDIR = Path.of("/tmp");

    private record ResponseSpec(AiMessage aiMessage, FinishReason finishReason, Throwable throwable) {
        static ResponseSpec respond(AiMessage msg, FinishReason reason) {
            return new ResponseSpec(msg, reason, null);
        }
        static ResponseSpec throwOnCall(Throwable t) {
            return new ResponseSpec(null, null, t);
        }
    }

    /** Fake streaming model — pops scripted responses. */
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
            if (spec.throwable != null) {
                handler.onError(spec.throwable);
                return;
            }
            ChatResponse response = ChatResponse.builder()
                    .aiMessage(spec.aiMessage)
                    .finishReason(spec.finishReason)
                    .tokenUsage(new TokenUsage(0, 0))
                    .build();
            handler.onCompleteResponse(response);
        }
    }

    private static AgentLoop newLoop(StreamingChatModel model) {
        return new AgentLoop(model, null, WORKDIR,
                List.<ToolSpecification>of(), Map.of());
    }

    @Test
    void happyPath_singleCall_returnsAiMessageAndAppendsToHistory() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(AiMessage.from("hello back"), FinishReason.STOP));
        AgentLoop loop = newLoop(fake);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        AiMessage reply = loop.run(history);

        assertEquals(2, history.size());
        assertEquals("hello back", reply.text());
        assertEquals("hello back", ((AiMessage) history.get(1)).text());
        assertEquals(1, fake.calls.get());
    }

    @Test
    void toolUse_callsHandlerAppendsResultAndContinues() {
        // First call: ask for tool use. Second call: STOP.
        AiMessage toolAi = AiMessage.from(
                "I'll run that tool",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("echo_tool")
                        .arguments("{}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("done"), FinishReason.STOP));

        Map<String, ToolHandler> handlers = Map.of("echo_tool", args -> "echo: ok");
        AgentLoop loop = new AgentLoop(fake, null, WORKDIR,
                List.<ToolSpecification>of(), handlers);

        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("do thing")));
        AiMessage reply = loop.run(history);

        // history: user, ai(tool), tool_result, ai(done)
        assertEquals(4, history.size());
        assertTrue(history.get(2) instanceof ToolExecutionResultMessage,
                "expected tool result, was: " + history.get(2).getClass().getSimpleName());
        assertEquals("done", reply.text());
        assertEquals(2, fake.calls.get());
    }

    @Test
    void streamingError_appendsErrorMessageAndReturns() {
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.throwOnCall(new RuntimeException("network down")));
        AgentLoop loop = newLoop(fake);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        AiMessage reply = loop.run(history);

        assertEquals(2, history.size());
        assertNotNull(reply);
        assertTrue(reply.text().startsWith("[Error]"),
                "expected [Error] message, was: " + reply.text());
        assertTrue(reply.text().contains("network down"),
                "expected error message, was: " + reply.text());
    }

    @Test
    void unknownTool_appendsErrorResultAndContinues() {
        // First call: tool_use for unknown. Second call: STOP.
        AiMessage toolAi = AiMessage.from(
                "trying it",
                List.of(ToolExecutionRequest.builder()
                        .id("tc-1")
                        .name("nonexistent_tool")
                        .arguments("{}")
                        .build()));
        FakeStreamingChatModel fake = new FakeStreamingChatModel(
                ResponseSpec.respond(toolAi, FinishReason.TOOL_EXECUTION),
                ResponseSpec.respond(AiMessage.from("ok then"), FinishReason.STOP));

        AgentLoop loop = newLoop(fake);
        List<ChatMessage> history = new ArrayList<>(List.of(UserMessage.from("hi")));
        AiMessage reply = loop.run(history);

        assertEquals(4, history.size());
        ToolExecutionResultMessage result = (ToolExecutionResultMessage) history.get(2);
        assertTrue(result.text().contains("Unknown tool"),
                "expected 'Unknown tool' result, was: " + result.text());
        assertEquals("ok then", reply.text());
    }
}
