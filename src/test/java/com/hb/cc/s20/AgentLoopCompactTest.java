package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Pins the {@code compact} tool — when the model calls it, the
 * AgentLoop calls {@link Compactor#compactHistory} and continues
 * with the trimmed history.
 */
class AgentLoopCompactTest {

    private static final class ScriptedChatModel implements StreamingChatModel {
        private final List<ChatResponse> script;
        private final AtomicInteger idx = new AtomicInteger();

        ScriptedChatModel(List<ChatResponse> script) { this.script = script; }

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            int i = idx.getAndIncrement();
            ChatResponse resp = i < script.size() ? script.get(i) : script.get(script.size() - 1);
            handler.onCompleteResponse(resp);
        }
    }

    private static String toJson(Map<String, Object> args) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : args.entrySet()) {
            if (!first) sb.append(",");
            sb.append("\"").append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v instanceof String s) sb.append("\"").append(s).append("\"");
            else sb.append(v);
            first = false;
        }
        sb.append("}");
        return sb.toString();
    }

    private static ChatResponse toolUseResponse(String toolName, Map<String, Object> args) {
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id("call_" + toolName)
                .name(toolName)
                .arguments(toJson(args))
                .build();
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(req))
                .finishReason(FinishReason.TOOL_EXECUTION)
                .tokenUsage(new TokenUsage(0, 0))
                .build();
    }

    private static ChatResponse stopResponse(String text) {
        return ChatResponse.builder()
                .aiMessage(AiMessage.from(text))
                .finishReason(FinishReason.STOP)
                .tokenUsage(new TokenUsage(0, 0))
                .build();
    }

    private AgentLoop makeLoop(@TempDir Path tmp,
                               List<ToolSpecification> specs,
                               Map<String, ToolHandler> handlers,
                               StreamingChatModel model) {
        SystemPromptBuilder promptBuilder = new SystemPromptBuilder(
                Map.of("identity", "test"));
        return new AgentLoop(model, promptBuilder, tmp,
                specs, handlers,
                new BackgroundTasks(),
                new CronScheduler(tmp.resolve(".scheduled.json")),
                new java.util.concurrent.locks.ReentrantLock(),
                new MessageBus(tmp.resolve(".mailboxes")),
                new ProtocolRegistry(),
                "lead",
                () -> {});
    }

    @Test
    void compact_dispatches_callsCompactHistory(@TempDir Path tmp) {
        // The compact tool handler delegates to Compactor.compactHistory
        // which we mock here to return a controlled summary.
        List<ToolSpecification> specs = new ArrayList<>();
        specs.add(ToolSpecification.builder()
                .name("compact")
                .description("Compact history.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("focus").build())
                .build());

        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        AtomicInteger compactCalls = new AtomicInteger();
        handlers.put("compact", args -> {
            compactCalls.incrementAndGet();
            return "[Compacted]\n\nSummary: did some work";
        });

        ScriptedChatModel model = new ScriptedChatModel(List.of(
                toolUseResponse("compact", Map.of("focus", "auth")),
                stopResponse("done")));

        AgentLoop loop = makeLoop(tmp, specs, handlers, model);
        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("compact now"));

        loop.run(history);

        assertEquals(1, compactCalls.get());
    }

    @Test
    void compact_appendsContinuationMessage(@TempDir Path tmp) {
        List<ToolSpecification> specs = new ArrayList<>();
        specs.add(ToolSpecification.builder()
                .name("compact")
                .description("Compact.")
                .parameters(JsonObjectSchema.builder().build())
                .build());

        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        handlers.put("compact", args -> "[Compacted]\n\nsummary text");

        ScriptedChatModel model = new ScriptedChatModel(List.of(
                toolUseResponse("compact", Map.of()),
                stopResponse("done")));

        AgentLoop loop = makeLoop(tmp, specs, handlers, model);
        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("compact now"));

        loop.run(history);

        // Find the [Compacted. Continue with summarized context.] message
        boolean found = false;
        for (ChatMessage m : history) {
            if (m instanceof UserMessage um) {
                if (um.singleText().contains("[Compacted. Continue")) {
                    found = true;
                    break;
                }
            }
        }
        org.junit.jupiter.api.Assertions.assertTrue(found,
                "expected [Compacted. Continue...] user message in history");
    }
}
