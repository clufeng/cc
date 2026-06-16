package com.hb.cc.s09;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link Subagent}: fresh messages[], safety limit,
 * summary-only return.
 */
class SubagentTest {

    /** A scripted {@link StreamingChatModel} that pulls responses from a queue. */
    private static StreamingChatModel scriptedModel(Deque<ChatResponse> scripted) {
        return new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                if (next.aiMessage().text() != null) {
                    handler.onPartialResponse(next.aiMessage().text());
                }
                handler.onCompleteResponse(next);
            }
        };
    }

    private static StreamingChatModel scriptedModel(Deque<ChatResponse> scripted,
                                                    List<ChatRequest> seen) {
        return new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                seen.add(req);
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                if (next.aiMessage().text() != null) {
                    handler.onPartialResponse(next.aiMessage().text());
                }
                handler.onCompleteResponse(next);
            }
        };
    }

    @Test
    void run_startsWithFreshMessagesContainingOnlyTheDescription(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "x");
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("ok"))
                .finishReason(FinishReason.STOP).build());

        List<ChatRequest> seen = new ArrayList<>();
        StreamingChatModel stub = scriptedModel(scripted, seen);

        HookRegistry hooks = new HookRegistry();
        Subagent sub = new Subagent(
                stub,
                SystemMessage.from("sub"),
                Tools.subSpecifications(),
                Tools.handlers(tmp, new TodoState()),
                hooks);

        String result = sub.run("read a.txt");
        assertEquals("ok", result);

        // The subagent's first request must have messages = [system, user(description)]
        ChatRequest first = seen.get(0);
        assertEquals(2, first.messages().size(),
                "subagent's first request should have only system + description; got " + first.messages().size());
        assertTrue(first.messages().get(0) instanceof SystemMessage);
        assertTrue(first.messages().get(1) instanceof UserMessage);
        assertEquals("read a.txt", ((UserMessage) first.messages().get(1)).singleText());
    }

    @Test
    void run_returnsFinalTextOnFirstStop(@TempDir Path tmp) {
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("the answer"))
                .finishReason(FinishReason.STOP).build());

        Subagent sub = new Subagent(scriptedModel(scripted), SystemMessage.from("sub"),
                Tools.subSpecifications(), Tools.handlers(tmp, new TodoState()),
                new HookRegistry());
        assertEquals("the answer", sub.run("do thing"));
    }

    @Test
    void run_executesToolThenReturnsText(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "hello");
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c1").name("read_file")
                                .arguments("{\"path\":\"a.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("summary of a.txt"))
                .finishReason(FinishReason.STOP).build());

        Subagent sub = new Subagent(scriptedModel(scripted), SystemMessage.from("sub"),
                Tools.subSpecifications(), Tools.handlers(tmp, new TodoState()),
                new HookRegistry());
        assertEquals("summary of a.txt", sub.run("summarise a.txt"));
    }

    @Test
    void run_respectsMaxTurnsSafetyLimit(@TempDir Path tmp) {
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        for (int i = 0; i < Subagent.MAX_TURNS + 5; i++) {
            scripted.add(ChatResponse.builder()
                    .aiMessage(AiMessage.from(List.of(
                            ToolExecutionRequest.builder().id("c" + i).name("read_file")
                                    .arguments("{\"path\":\"missing-" + i + ".txt\"}").build())))
                    .finishReason(FinishReason.TOOL_EXECUTION).build());
        }
        int[] callCount = {0};
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                callCount[0]++;
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                handler.onCompleteResponse(next);
            }
        };
        Subagent sub = new Subagent(stub, SystemMessage.from("sub"),
                Tools.subSpecifications(), Tools.handlers(tmp, new TodoState()),
                new HookRegistry());
        String result = sub.run("endless loop");
        assertTrue(result != null && !result.isEmpty(),
                "subagent should return a non-empty string on safety-limit termination");
        assertTrue(callCount[0] <= Subagent.MAX_TURNS + 1,
                "subagent should not exceed MAX_TURNS model calls; was " + callCount[0]);
    }

    @Test
    void run_fallsBackToScanningBackwardsIfLastTurnWasToolUse(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("a.txt"), "x");
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("c1").name("read_file")
                                .arguments("{\"path\":\"a.txt\"}").build())))
                .finishReason(FinishReason.TOOL_EXECUTION).build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(""))
                .finishReason(FinishReason.STOP).build());

        Subagent sub = new Subagent(scriptedModel(scripted), SystemMessage.from("sub"),
                Tools.subSpecifications(), Tools.handlers(tmp, new TodoState()),
                new HookRegistry());
        String result = sub.run("fallback test");
        assertTrue(result != null, "fallback should return non-null, was: " + result);
        assertFalse(result.startsWith("Error:") || result.isBlank(),
                "fallback should not surface an error; was: " + result);
    }
}
