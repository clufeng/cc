package com.hb.cc.springai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One-shot sub-agent — fresh model call, fixed sub-tools
 * (read, write, edit, glob, bash), returns the final assistant
 * text. Mirrors the Python teaching example's
 * {@code spawn_subagent(description)}.
 *
 * <p>Spring AI port: uses Spring AI's {@link ChatModel} and tool
 * callbacks directly; the message history is built locally and the
 * sub-tool handlers are passed in by the caller.
 */
public final class SubAgent {

    /** Hard cap on agent iterations to prevent runaway loops. */
    public static final int MAX_ITERATIONS = 30;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private SubAgent() {}

    public static String spawn(String description, ChatModel model,
                               Path workdir, Map<String, ToolHandler> subHandlers) {
        return spawn(description, model, workdir, subHandlers, List.of());
    }

    public static String spawn(String description, ChatModel model,
                               Path workdir, Map<String, ToolHandler> subHandlers,
                               List<org.springframework.ai.chat.messages.Message> extraMessages) {
        List<org.springframework.ai.chat.messages.Message> messages = new ArrayList<>();
        if (extraMessages != null) messages.addAll(extraMessages);
        messages.add(UserMessage.builder().text(description).build());

        for (int i = 0; i < MAX_ITERATIONS; i++) {
            Prompt prompt = new Prompt(messages, ToolCallingChatOptions.builder()
                    .toolCallbacks(buildSubToolCallbacks(workdir, subHandlers))
                    .build());
            ChatResponse resp;
            try {
                resp = model.call(prompt);
            } catch (Exception e) {
                return "Subagent failed: " + e.getMessage();
            }
            AssistantMessage ai = resp.getResult() != null
                    ? resp.getResult().getOutput()
                    : new AssistantMessage("");
            messages.add(ai);
            if (ai.getToolCalls() == null || ai.getToolCalls().isEmpty()) {
                return extractText(ai);
            }
            for (AssistantMessage.ToolCall call : ai.getToolCalls()) {
                ToolHandler h = subHandlers != null ? subHandlers.get(call.name()) : null;
                String output;
                if (h == null) {
                    output = "Unknown: " + call.name();
                } else {
                    try {
                        output = h.execute(parseArgs(call.arguments()));
                    } catch (Exception e) {
                        output = "Error: " + e.getMessage();
                    }
                }
                messages.add(UserMessage.builder()
                        .text("[tool_result id=" + call.id() + "] " + output)
                        .build());
            }
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Object m = messages.get(i);
            if (m instanceof AssistantMessage a) {
                String t = extractText(a);
                if (!t.isEmpty()) return t;
            }
        }
        return "Subagent finished without a text summary.";
    }

    private static String extractText(AssistantMessage ai) {
        return ai.getText() == null ? "" : ai.getText();
    }

    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, ARGS_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<ToolCallback> buildSubToolCallbacks(
            Path workdir, Map<String, ToolHandler> subHandlers) {
        if (subHandlers == null) return List.of();
        List<ToolCallback> out = new ArrayList<>();
        if (subHandlers.containsKey("bash")) {
            out.add(Tools.callback("bash", "Run a shell command.",
                    Map.of("type", "object",
                            "properties", Map.of("command", Map.of("type", "string")),
                            "required", List.of("command")),
                    subHandlers.get("bash")));
        }
        if (subHandlers.containsKey("read_file")) {
            out.add(Tools.callback("read_file", "Read file contents.",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string"),
                                    "limit", Map.of("type", "integer")),
                            "required", List.of("path")),
                    subHandlers.get("read_file")));
        }
        if (subHandlers.containsKey("write_file")) {
            out.add(Tools.callback("write_file", "Write content to a file.",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string"),
                                    "content", Map.of("type", "string")),
                            "required", List.of("path", "content")),
                    subHandlers.get("write_file")));
        }
        if (subHandlers.containsKey("edit_file")) {
            out.add(Tools.callback("edit_file", "Replace exact text in a file once.",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "path", Map.of("type", "string"),
                                    "old_text", Map.of("type", "string"),
                                    "new_text", Map.of("type", "string")),
                            "required", List.of("path", "old_text", "new_text")),
                    subHandlers.get("edit_file")));
        }
        if (subHandlers.containsKey("glob")) {
            out.add(Tools.callback("glob", "Find files matching a glob pattern.",
                    Map.of("type", "object",
                            "properties", Map.of(
                                    "pattern", Map.of("type", "string")),
                            "required", List.of("pattern")),
                    subHandlers.get("glob")));
        }
        return out;
    }
}