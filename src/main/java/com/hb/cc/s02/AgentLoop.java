package com.hb.cc.s02;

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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The s02 agent loop — streaming variant.
 *
 * <p>Structure is identical to s01: send messages → check stop reason → if
 * the model requested tools, execute each one and feed results back. The
 * only change vs. s01 is the tool execution line — instead of a hard-coded
 * {@code runBash(...)} call, we look the handler up in the dispatch map.
 *
 * <p>Each model turn streams through a {@link StreamingPrinter}: visible
 * response tokens render in the terminal default color, thinking tokens
 * render dimmed (gray), and the assembled {@link ChatResponse} is collected
 * via a {@code CompletableFuture} which we await synchronously before
 * inspecting the finish reason.
 *
 * <pre>
 * s01: output = run_bash(block.input["command"])
 * s02: output = TOOL_HANDLERS[block.name](**block.input)
 * </pre>
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String RESET = ESC + "[0m";

    private final StreamingChatModel model;
    private final SystemMessage system;
    private final List<ToolSpecification> toolSpecs;
    private final Map<String, ToolHandler> handlers;

    public AgentLoop(StreamingChatModel model,
                     SystemMessage system,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers) {
        this.model = model;
        this.system = system;
        this.toolSpecs = toolSpecs;
        this.handlers = handlers;
    }

    /**
     * Drive the conversation until the model stops requesting tools.
     *
     * <p>The history is mutated in place — the assistant turn and the
     * tool-result turn for each iteration are appended.
     */
    public AiMessage run(List<ChatMessage> history) {
        AiMessage last;
        while (true) {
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
            // Anthropic expects tool results to be returned as separate user-role messages.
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

            String output;
            ToolHandler handler = handlers.get(req.name());
            if (handler == null) {
                output = "Unknown tool: " + req.name();
            } else {
                try {
                    Map<String, Object> args = parseArguments(req.arguments());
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
        if (json == null || json.isBlank()) {
            return Map.of();
        }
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
