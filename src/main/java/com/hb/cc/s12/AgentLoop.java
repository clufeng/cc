package com.hb.cc.s12;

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
 * s12's agent loop — minimal, focused on the task system.
 *
 * <p>Mirrors s10's streaming + tool-dispatch loop, then exposes it to
 * 8 tools (3 file/shell + 5 task). The teaching example strips s11's
 * full error recovery ({@code RecoveryState}/{@code RetryPolicy}/
 * {@code ReactiveCompact}/escalation/continuation/retry) so the
 * student's attention stays on the task graph. The two layers
 * (recovery + tasks) compose naturally in real CC; in the teaching
 * example they don't.
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String RED = ESC + "[31m";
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
     * Drive the conversation until the model stops requesting tools or
     * the loop exits via an unrecoverable error. The {@code history}
     * list is mutated in place.
     */
    public AiMessage run(List<ChatMessage> history) {
        while (true) {
            ChatRequest request = buildRequest(history);
            ChatResponse response;
            try {
                response = callOnce(request);
            } catch (Throwable e) {
                Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
                        ? e.getCause() : e;
                String name = cause.getClass().getSimpleName();
                String msg = String.valueOf(cause.getMessage());
                System.out.println(RED + "[unrecoverable] " + name + RESET);
                AiMessage errMsg = AiMessage.from("[Error] " + name + ": " + msg);
                history.add(errMsg);
                return errMsg;
            }

            AiMessage aiMessage = response.aiMessage();
            FinishReason finish = response.metadata().finishReason();
            history.add(aiMessage);

            if (finish != FinishReason.TOOL_EXECUTION) {
                return aiMessage;
            }

            // Tool execution
            List<ToolExecutionResultMessage> results = executeRequests(aiMessage.toolExecutionRequests());
            history.addAll(results);
        }
    }

    private ChatRequest buildRequest(List<ChatMessage> history) {
        Map<String, Object> context = SystemPromptBuilder.buildContext(
                workdir,
                List.copyOf(handlers.keySet()),
                workdir.resolve(".memory").resolve("MEMORY.md"));
        String systemText = promptBuilder != null
                ? promptBuilder.get(context)
                : "You are a coding agent. Act, don't explain.";
        SystemMessage system = SystemMessage.from(systemText);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(system);
        messages.addAll(history);

        return ChatRequest.builder()
                .messages(messages)
                .toolSpecifications(toolSpecs)
                .build();
    }

    /** Single streaming call — reuses the same StreamingPrinter only once. */
    private ChatResponse callOnce(ChatRequest request) {
        StreamingPrinter printer = new StreamingPrinter();
        model.chat(request, printer);
        return printer.future().join();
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

    /** Convenience: append a user turn to {@code history} and run one round. */
    public AiMessage ask(List<ChatMessage> history, String userText) {
        history.add(UserMessage.from(userText));
        return run(history);
    }
}
