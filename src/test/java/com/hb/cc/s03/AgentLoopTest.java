package com.hb.cc.s03;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link AgentLoop} against a scripted {@link StreamingChatModel} stub.
 *
 * <p>Each scripted turn replays:
 *   1. one {@code onPartialThinking} chunk (so we exercise the dimmed-thinking path),
 *   2. one or more {@code onPartialResponse} chunks for the visible text,
 *   3. {@code onCompleteResponse} carrying the same {@link ChatResponse} the
 *      old test used (tool_use or final text).
 */
class AgentLoopTest {

    @Test
    void dispatchesToolThenTerminates(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("hello.txt"), "hi");

        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder()
                                .id("call-1")
                                .name("read_file")
                                .arguments("{\"path\":\"hello.txt\"}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("The file contains: hi"))
                .finishReason(FinishReason.STOP)
                .build());

        List<ChatRequest> seen = new ArrayList<>();
        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                seen.add(req);
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException(
                            "loop asked for more responses than scripted"));
                    return;
                }
                handler.onPartialThinking(new PartialThinking("Let me think..."));
                if (next.aiMessage().text() != null) {
                    handler.onPartialResponse(next.aiMessage().text());
                }
                handler.onCompleteResponse(next);
            }
        };

        // Read_file on a path inside @TempDir is safe — default permission pipeline ALLOWs.
        Permission permission = new Permission(
                tmp,
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(new ByteArrayOutputStream()));

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp),
                permission);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("Read hello.txt"));
        AiMessage last = loop.run(history);

        assertNotNull(last);
        assertEquals("The file contains: hi", last.text());
        assertTrue(scripted.isEmpty(), "loop should have consumed both scripted responses");
        assertEquals(2, seen.size(), "loop should have made exactly two model calls");

        ChatMessage tail = history.get(history.size() - 1);
        assertTrue(tail instanceof AiMessage, "final history message should be assistant text");

        boolean sawToolResult = history.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage);
        assertTrue(sawToolResult, "history should contain a ToolExecutionResultMessage");
    }

    @Test
    void deniesToolWhenPermissionRejects(@TempDir Path tmp) throws Exception {
        // First scripted turn asks to write a file outside the workspace; we use a
        // Permission configured to deny all write_file calls. The loop should NOT
        // execute the handler and should append "Permission denied." to the history.
        Deque<ChatResponse> scripted = new ArrayDeque<>();
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(
                        ToolExecutionRequest.builder()
                                .id("call-deny")
                                .name("write_file")
                                .arguments("{\"path\":\"/etc/never.txt\",\"content\":\"x\"}")
                                .build())))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .build());
        scripted.add(ChatResponse.builder()
                .aiMessage(AiMessage.from("Understood, will not write there."))
                .finishReason(FinishReason.STOP)
                .build());

        StreamingChatModel stub = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest req, StreamingChatResponseHandler handler) {
                ChatResponse next = scripted.poll();
                if (next == null) {
                    handler.onError(new IllegalStateException("scripted empty"));
                    return;
                }
                handler.onPartialResponse(next.aiMessage().text());
                handler.onCompleteResponse(next);
            }
        };

        // Hand-rolled Permission that always denies — no user prompts needed.
        Permission alwaysDeny = new Permission(
                tmp,
                new ByteArrayInputStream(new byte[0]),
                new PrintStream(new ByteArrayOutputStream()),
                Permission.DEFAULT_DENY_LIST,
                List.of(new Permission.Rule(
                        List.of("write_file", "edit_file", "bash", "read_file", "glob"),
                        args -> true,
                        "test: deny everything")));

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp),
                alwaysDeny);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("write to /etc/never.txt"));
        AiMessage last = loop.run(history);

        // The model was told the call was denied
        assertEquals("Understood, will not write there.", last.text());

        // The history should contain a ToolExecutionResultMessage carrying the
        // denial text, and it must NOT contain a successful write result.
        List<ToolExecutionResultMessage> toolResults = history.stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> (ToolExecutionResultMessage) m)
                .toList();
        assertEquals(1, toolResults.size(), "expected exactly one tool result message");
        assertEquals(AgentLoop.DENIED_MESSAGE, toolResults.get(0).text());
    }
}
