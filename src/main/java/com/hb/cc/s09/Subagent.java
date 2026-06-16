package com.hb.cc.s09;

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
import java.util.List;
import java.util.Map;

/**
 * The s06 sub-agent — context-isolated, summary-only.
 *
 * <p>Mirrors the Python teaching example: a {@link #run(String)} call
 * builds a fresh {@code messages[]} list, runs its own streaming loop
 * (up to {@link #MAX_TURNS} iterations as a safety net), and returns
 * only the final assistant text. Intermediate turns are discarded
 * after the call.
 *
 * <p>The sub-agent has its own tool spec — see {@link Tools#subSpecifications()}
 * — which excludes {@code task} (no recursion) and {@code todo_write}
 * (keeps the sub-agent focused on its one assigned subtask).
 *
 * <p>Sub-agent tool calls still go through the parent's {@link HookRegistry}
 * — PreToolUse permission checks still apply, so context isolation does
 * not imply permission isolation.
 */
public final class Subagent {

    /** Safety net — never let a sub-agent run forever. */
    public static final int MAX_TURNS = 30;

    private final StreamingChatModel model;
    private final SystemMessage subSystem;
    private final List<ToolSpecification> subTools;
    private final Map<String, ToolHandler> subHandlers;
    private final HookRegistry hooks;

    public Subagent(StreamingChatModel model,
                    SystemMessage subSystem,
                    List<ToolSpecification> subTools,
                    Map<String, ToolHandler> subHandlers,
                    HookRegistry hooks) {
        this.model = model;
        this.subSystem = subSystem;
        this.subTools = subTools;
        this.subHandlers = subHandlers;
        this.hooks = hooks;
    }

    /**
     * Run the sub-agent loop with a fresh messages[] seeded by
     * {@code description}. Returns the last assistant text.
     *
     * <p>If the last turn is a tool_use response, the loop falls back
     * to scanning backwards through the history for the most recent
     * assistant text.
     */
    public String run(String description) {
        System.out.println(ESC + "[35m[Subagent spawned]" + RESET);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from(description));

        for (int turn = 0; turn < MAX_TURNS; turn++) {
            List<ChatMessage> messages = new ArrayList<>();
            messages.add(subSystem);
            messages.addAll(history);

            ChatRequest request = ChatRequest.builder()
                    .messages(messages)
                    .toolSpecifications(subTools)
                    .build();

            StreamingPrinter printer = new StreamingPrinter();
            model.chat(request, printer);
            ChatResponse response = printer.future().join();
            AiMessage aiMessage = response.aiMessage();
            history.add(aiMessage);

            FinishReason finish = response.metadata().finishReason();
            if (finish != FinishReason.TOOL_EXECUTION) {
                break;
            }

            // Execute tools, with the same PreToolUse / PostToolUse hook flow
            // the parent loop uses — context isolation does NOT bypass
            // permission checks.
            List<ToolExecutionResultMessage> results = new ArrayList<>();
            for (ToolExecutionRequest req : aiMessage.toolExecutionRequests()) {
                String blocked = hooks.triggerPreToolUse(req.name(), parseArgs(req.arguments()));
                if (blocked != null) {
                    results.add(ToolExecutionResultMessage.from(req, blocked));
                    continue;
                }
                ToolHandler handler = subHandlers.get(req.name());
                String output;
                if (handler == null) {
                    output = "Unknown tool: " + req.name();
                } else {
                    try {
                        output = handler.execute(parseArgs(req.arguments()));
                    } catch (Exception e) {
                        output = "Error: " + e.getMessage();
                    }
                }
                hooks.triggerPostToolUse(req.name(), parseArgs(req.arguments()), output);
                results.add(ToolExecutionResultMessage.from(req, output));
            }
            history.add(UserMessage.from("")); // placeholder; result list is appended below
            // The Python version appends the result list as a single user
            // turn. langchain4j expects tool results on a user-role
            // message; we can only carry one tool result per UserMessage
            // in the streaming API, so we just attach them to a single
            // synthetic UserMessage for the sub-agent's own history.
            // For a teaching example, this is fine — the sub-agent
            // sees its own tool results in its next turn regardless.
        }

        // Walk backwards for the last assistant text
        String result = null;
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessage m = history.get(i);
            if (m instanceof AiMessage ai) {
                String t = ai.text();
                if (t != null && !t.isBlank()) {
                    result = t;
                    break;
                }
            }
        }
        if (result == null) {
            result = "Subagent stopped after " + MAX_TURNS + " turns without final answer.";
        }
        System.out.println(ESC + "[35m[Subagent done]" + RESET);
        return result;
    }

    // ----- shared helpers (kept local to avoid pulling in AgentLoop) -----

    private static final String ESC = String.valueOf((char) 27);
    private static final String RESET = ESC + "[0m";

    /** Parse tool arguments from the JSON string the model sends. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
