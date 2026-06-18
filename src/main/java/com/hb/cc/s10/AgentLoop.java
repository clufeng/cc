package com.hb.cc.s10;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * s10's agent loop — minimal: 3 tools, no hooks, no compactor, no memory.
 * Uses {@link SystemPromptBuilder} to assemble the system prompt at
 * runtime based on real state.
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String RESET = ESC + "[0m";

    private final StreamingChatModel model;
    private final SystemPromptBuilder promptBuilder;
    private final Path workdir;
    private final List<ToolSpecification> toolSpecs;
    private final Map<String, ToolHandler> handlers;

    public AgentLoop(StreamingChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers) {
        this.model = model;
        this.promptBuilder = promptBuilder;
        this.workdir = workdir;
        this.toolSpecs = toolSpecs;
        this.handlers = handlers;
    }

    /**
     * Drive the conversation until the model stops requesting tools.
     *
     * <p>At the start of each turn: rebuild the context (real state →
     * map), then call {@code promptBuilder.get(context)} (assemble +
     * cache). After each tool round: rebuild context and re-call
     * {@code get} (the cache short-circuits when context is unchanged).
     */
    public AiMessage run(List<ChatMessage> history) {
        AiMessage last;
        while (true) {
            // Build context from real state + assemble (or cache-hit) the prompt
            java.util.Map<String, Object> context = SystemPromptBuilder.buildContext(
                    workdir,
                    java.util.List.copyOf(handlers.keySet()),
                    workdir.resolve(".memory").resolve("MEMORY.md"));
            String systemText = promptBuilder.get(context);
            SystemMessage system = SystemMessage.from(systemText);

            List<ChatMessage> messages = new ArrayList<>();
            messages.add(system);
            messages.addAll(history);

            ChatRequest request = ChatRequest.builder()
                    .messages(messages)
                    .toolSpecifications(toolSpecs)
                    .build();

            StreamingPrinter printer = new StreamingPrinter();
            model.chat(request, printer);
            ChatResponse response = printer.future().join();
            AiMessage aiMessage = response.aiMessage();
            history.add(aiMessage);
            last = aiMessage;

            FinishReason finish = response.metadata().finishReason();
            if (finish != FinishReason.TOOL_EXECUTION) {
                return last;
            }

            List<ToolExecutionResultMessage> results = executeRequests(aiMessage.toolExecutionRequests());
            history.addAll(results);
        }
    }

    private List<ToolExecutionResultMessage> executeRequests(List<ToolExecutionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Collections.emptyList();
        }
        List<ToolExecutionResultMessage> results = new ArrayList<>(requests.size());
        for (ToolExecutionRequest req : requests) {
            System.out.println(YELLOW + "> " + req.name() + RESET);

            Map<String, Object> args = parseArguments(req.arguments());

            String output;
            ToolHandler handler = handlers.get(req.name());
            if (handler == null) {
                output = "Unknown tool: " + req.name();
            } else {
                try {
                    output = handler.execute(args);
                } catch (Exception e) {
                    output = "Error: " + e.getMessage();
                }
            }

            String preview = output.length() > 200 ? output.substring(0, 200) + "..." : output;
            System.out.println(preview);

            results.add(ToolExecutionResultMessage.from(req, output));
        }
        return results;
    }

    private static Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, ARGS_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse tool arguments: " + json, e);
        }
    }

    /**
     * Convenience: append a user turn to {@code history} and run one round.
     */
    public AiMessage ask(List<ChatMessage> history, String userText) {
        history.add(UserMessage.from(userText));
        return run(history);
    }
}
