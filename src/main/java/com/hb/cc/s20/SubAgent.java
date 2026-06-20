package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * s20: one-shot sub-agent — fresh model call, fixed sub-tools
 * (read, write, edit, glob, bash), returns the final assistant
 * text. Mirrors the Python teaching example's
 * {@code spawn_subagent(description)}.
 *
 * <p>Caller supplies the sub-tool {@link ToolHandler}s and a
 * {@link ChatModel} (typically the same one the Lead uses).
 */
public final class SubAgent {

    /** Hard cap on agent iterations to prevent runaway loops. */
    public static final int MAX_ITERATIONS = 30;

    private SubAgent() {}

    public static String spawn(String description, ChatModel model,
                               Path workdir, Map<String, ToolHandler> subHandlers) {
        return spawn(description, model, workdir, subHandlers, List.of());
    }

    public static String spawn(String description, ChatModel model,
                               Path workdir, Map<String, ToolHandler> subHandlers,
                               List<ChatMessage> extraMessages) {
        List<ChatMessage> messages = new ArrayList<>();
        if (extraMessages != null) messages.addAll(extraMessages);
        messages.add(UserMessage.from(description));

        List<ToolSpecification> subTools = buildSubToolSpecs();

        for (int i = 0; i < MAX_ITERATIONS; i++) {
            ChatRequest req = ChatRequest.builder()
                    .messages(messages)
                    .toolSpecifications(subTools)
                    .build();
            ChatResponse resp;
            try {
                resp = model.chat(req);
            } catch (Exception e) {
                return "Subagent failed: " + e.getMessage();
            }
            AiMessage ai = resp.aiMessage();
            messages.add(ai);
            // Check stop reason
            if (resp.metadata() != null
                    && resp.metadata().finishReason() != FinishReason.TOOL_EXECUTION) {
                return extractText(ai);
            }
            // If the response has no tool_use blocks, we're done
            if (ai.toolExecutionRequests() == null || ai.toolExecutionRequests().isEmpty()) {
                return extractText(ai);
            }
            // Dispatch each tool_use
            for (var ter : ai.toolExecutionRequests()) {
                ToolHandler h = subHandlers != null ? subHandlers.get(ter.name()) : null;
                String output;
                if (h == null) {
                    output = "Unknown: " + ter.name();
                } else {
                    try {
                        output = h.execute(parseArgs(ter.arguments()));
                    } catch (Exception e) {
                        output = "Error: " + e.getMessage();
                    }
                }
                messages.add(ToolExecutionResultMessage.from(ter, output));
            }
        }
        // Reached MAX_ITERATIONS — return the last text we got
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m instanceof AiMessage a) {
                String t = extractText(a);
                if (!t.isEmpty()) return t;
            }
        }
        return "Subagent finished without a text summary.";
    }

    private static String extractText(AiMessage ai) {
        return ai.text() == null ? "" : ai.text();
    }

    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** The 5 sub-tools the sub-agent has access to. */
    public static List<ToolSpecification> buildSubToolSpecs() {
        ToolSpecification bash = ToolSpecification.builder()
                .name("bash")
                .description("Run a shell command.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("command")
                        .required("command")
                        .build())
                .build();
        ToolSpecification read = ToolSpecification.builder()
                .name("read_file")
                .description("Read file contents.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path")
                        .addProperty("limit", dev.langchain4j.model.chat.request.json.JsonIntegerSchema.builder().build())
                        .required("path")
                        .build())
                .build();
        ToolSpecification write = ToolSpecification.builder()
                .name("write_file")
                .description("Write content to a file.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path")
                        .addStringProperty("content")
                        .required("path", "content")
                        .build())
                .build();
        ToolSpecification edit = ToolSpecification.builder()
                .name("edit_file")
                .description("Replace exact text in a file once.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path")
                        .addStringProperty("old_text")
                        .addStringProperty("new_text")
                        .required("path", "old_text", "new_text")
                        .build())
                .build();
        ToolSpecification glob = ToolSpecification.builder()
                .name("glob")
                .description("Find files matching a glob pattern.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("pattern")
                        .required("pattern")
                        .build())
                .build();
        return List.of(bash, read, write, edit, glob);
    }
}
