package com.hb.cc.s04;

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
 * The s04 agent loop — streaming + hooks variant.
 *
 * <p>Structure is identical to s01: send messages → check stop reason → if
 * the model requested tools, execute each one and feed results back.
 *
 * <p>The s02 dispatch map and s03 streaming are preserved. The s04 change
 * replaces s03's hard-coded {@code permission.check(...)} call with the
 * hook registry's {@code triggerPreToolUse(name, args)}. On a non-null
 * result (any PreToolUse hook blocks) we synthesize a
 * {@link ToolExecutionResultMessage} with the hook's denial string and
 * skip the handler.
 *
 * <p>After each successful tool execution we trigger PostToolUse hooks,
 * and before exiting we trigger Stop hooks — a non-null Stop result
 * forces the loop to continue, injecting the string as a user message.
 *
 * <pre>
 * s01: output = run_bash(block.input["command"])
 * s02: output = TOOL_HANDLERS[block.name](**block.input)
 * s03: if (!permission.check(name, args)) continue;
 * s04: if (hooks.triggerPreToolUse(name, args) != null) continue;
 *      output = TOOL_HANDLERS[block.name](**block.input)
 *      hooks.triggerPostToolUse(name, args, output);
 * </pre>
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String RED = ESC + "[31m";
    private static final String RESET = ESC + "[0m";

    /** Returned to the model when a PreToolUse hook blocks a tool call. */
    static final String DENIED_MESSAGE = "Permission denied.";

    private final StreamingChatModel model;
    private final SystemMessage system;
    private final List<ToolSpecification> toolSpecs;
    private final Map<String, ToolHandler> handlers;
    private final HookRegistry hooks;

    public AgentLoop(StreamingChatModel model,
                     SystemMessage system,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers,
                     HookRegistry hooks) {
        this.model = model;
        this.system = system;
        this.toolSpecs = toolSpecs;
        this.handlers = handlers;
        this.hooks = hooks;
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
                // s04: trigger Stop hooks; non-null result forces continuation
                String continueMessage = hooks.triggerStop(history);
                if (continueMessage != null) {
                    history.add(UserMessage.from(continueMessage));
                    continue;
                }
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

            Map<String, Object> args = parseArguments(req.arguments());

            // s04: gate every tool call through the PreToolUse hooks
            String blocked = hooks.triggerPreToolUse(req.name(), args);
            if (blocked != null) {
                System.out.println(RED + "⛔ " + blocked + RESET);
                results.add(ToolExecutionResultMessage.from(req, blocked));
                continue;
            }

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

            // s04: trigger PostToolUse hooks (fire-and-forget)
            hooks.triggerPostToolUse(req.name(), args, output);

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
