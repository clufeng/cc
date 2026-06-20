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

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the todo nudge — every 3 rounds without a {@code todo_write},
 * inject a {@code <reminder>Update your todos.</reminder>}.
 */
class AgentLoopTodoNudgeTest {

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
        AgentLoop loop = new AgentLoop(model, promptBuilder, tmp,
                specs, handlers,
                new BackgroundTasks(),
                new CronScheduler(tmp.resolve(".scheduled.json")),
                new java.util.concurrent.locks.ReentrantLock(),
                new MessageBus(tmp.resolve(".mailboxes")),
                new ProtocolRegistry(),
                "lead",
                () -> {});
        loop.setTodoTracker(new TodoTracker());
        return loop;
    }

    @Test
    void todoNudge_firesAfter3Rounds(@TempDir Path tmp) {
        List<ToolSpecification> specs = new ArrayList<>();
        specs.add(ToolSpecification.builder()
                .name("bash")
                .description("Run.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("command").required("command").build())
                .build());

        Map<String, ToolHandler> handlers = new LinkedHashMap<>();
        handlers.put("bash", args -> "ok");

        // 4 bash calls then stop. After 3 rounds, the loop should
        // inject a <reminder> message before the 4th model call.
        ScriptedChatModel model = new ScriptedChatModel(List.of(
                toolUseResponse("bash", Map.of("command", "ls")),
                toolUseResponse("bash", Map.of("command", "ls")),
                toolUseResponse("bash", Map.of("command", "ls")),
                toolUseResponse("bash", Map.of("command", "ls")),
                stopResponse("done")));

        AgentLoop loop = makeLoop(tmp, specs, handlers, model);
        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("go"));

        loop.run(history);

        // Check that a <reminder>...</reminder> message was injected
        boolean found = false;
        for (ChatMessage m : history) {
            if (m instanceof UserMessage um) {
                if (um.singleText().contains("<reminder>")
                        && um.singleText().contains("Update your todos")) {
                    found = true;
                    break;
                }
            }
        }
        assertTrue(found, "expected <reminder>Update your todos.</reminder> message in history");
    }
}
