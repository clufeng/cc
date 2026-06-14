package com.hb.cc.s02;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link AgentLoop} against a scripted {@link ChatModel} stub so we can
 * verify dispatch + termination without hitting the live Anthropic API.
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
        ChatModel stub = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest req) {
                seen.add(req);
                ChatResponse next = scripted.poll();
                if (next == null) {
                    throw new IllegalStateException("loop asked for more responses than scripted");
                }
                return next;
            }
        };

        AgentLoop loop = new AgentLoop(
                stub,
                SystemMessage.from("test"),
                Tools.specifications(),
                Tools.handlers(tmp));

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("Read hello.txt"));
        AiMessage last = loop.run(history);

        assertNotNull(last);
        assertEquals("The file contains: hi", last.text());
        assertTrue(scripted.isEmpty(), "loop should have consumed both scripted responses");
        assertEquals(2, seen.size(), "loop should have made exactly two model calls");

        // After the loop the history must end with: assistant(text) — and the
        // turn before it must be the tool result message we synthesized.
        ChatMessage tail = history.get(history.size() - 1);
        assertTrue(tail instanceof AiMessage, "final history message should be assistant text");

        boolean sawToolResult = history.stream().anyMatch(m -> m instanceof ToolExecutionResultMessage);
        assertTrue(sawToolResult, "history should contain a ToolExecutionResultMessage");
    }
}
