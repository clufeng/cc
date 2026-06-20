package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link SubAgent#spawn} one-shot subagent — fresh model
 * call, fixed sub-tools, returns the final assistant text.
 */
class SubAgentTest {

    /** Scripted model — returns the next response on each call. */
    private static final class ScriptedModel implements ChatModel {
        private final List<ChatResponse> script;
        private final AtomicInteger idx = new AtomicInteger();

        ScriptedModel(List<ChatResponse> script) { this.script = script; }

        @Override
        public ChatResponse chat(ChatRequest request) {
            int i = idx.getAndIncrement();
            return i < script.size() ? script.get(i) : script.get(script.size() - 1);
        }
    }

    private static ChatResponse stopResponse(String text) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(text))
                .finishReason(FinishReason.STOP)
                .tokenUsage(new TokenUsage(0, 0))
                .build();
    }

    @Test
    void returnsFinalText(@TempDir Path tmp) {
        ChatModel model = new ScriptedModel(List.of(
                stopResponse("I am done. Here is the answer.")));
        String out = SubAgent.spawn("Compute 2+2", model, tmp, Map.of());
        assertEquals("I am done. Here is the answer.", out);
    }

    @Test
    void dispatchesToolUseOnce(@TempDir Path tmp) {
        // First call: model says "use bash". Second call: model says "done".
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id("c1").name("bash").arguments("{\"command\":\"echo hi\"}")
                .build();
        ChatResponse toolUse = ChatResponse.builder()
                .aiMessage(AiMessage.from(req))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .tokenUsage(new TokenUsage(0, 0))
                .build();
        ScriptedModel model = new ScriptedModel(List.of(
                toolUse,
                stopResponse("Done.")));
        String out = SubAgent.spawn("echo hi", model, tmp,
                Map.of("bash", args -> "hi output"));
        assertEquals("Done.", out);
    }
}
