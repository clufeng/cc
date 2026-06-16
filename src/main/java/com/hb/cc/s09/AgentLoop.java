package com.hb.cc.s09;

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
 * <p>s05 adds a nag reminder: if the model hasn't called {@code todo_write}
 * for 3 consecutive turns, the loop injects a {@code <reminder>} user
 * message at the start of the next turn. Calling {@code todo_write}
 * resets the counter.
 *
 * <pre>
 * s01: output = run_bash(block.input["command"])
 * s02: output = TOOL_HANDLERS[block.name](**block.input)
 * s03: if (!permission.check(name, args)) continue;
 * s04: if (hooks.triggerPreToolUse(name, args) != null) continue;
 *      output = TOOL_HANDLERS[block.name](**block.input)
 *      hooks.triggerPostToolUse(name, args, output);
 * s05: if (roundsSinceTodo >= 3) inject <reminder>;
 *      if (name == "todo_write") roundsSinceTodo = 0;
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

    /** The number of consecutive turns the model has gone without calling todo_write. */
    private static final int NAG_THRESHOLD = 3;

    /** Reminder text injected when the nag threshold is reached. */
    static final String NAG_REMINDER_TEXT = "<reminder>Update your todos.</reminder>";

    private final StreamingChatModel model;
    private SystemMessage system;
    private final List<ToolSpecification> toolSpecs;
    private final Map<String, ToolHandler> handlers;
    private final HookRegistry hooks;
    private Compactor compactor;
    private Memory memory;
    private int roundsSinceTodo = 0;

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

    /** s08: inject a Compactor. If null, no compaction happens. */
    public void setCompactor(Compactor compactor) {
        this.compactor = compactor;
    }

    /** s09: inject a Memory. If null, no memory operations happen. */
    public void setMemory(Memory memory) {
        this.memory = memory;
    }

    /**
     * s09: rebuild the SYSTEM message from the current memory index.
     * The Python teaching example does this once per user turn (so the
     * index can be updated between turns without invalidating the
     * main agent's current conversation). Callers should pass the
     * base system prompt; this method appends the memory section.
     */
    public void rebuildSystemWithMemory(String baseSystem) {
        if (memory == null) {
            this.system = SystemMessage.from(baseSystem);
            return;
        }
        String index = memory.readIndex();
        String memoriesSection = index.isEmpty() ? "" : "\n\nMemories available:\n" + index;
        this.system = SystemMessage.from(baseSystem + memoriesSection
                + "\nRelevant memories are injected below. "
                + "Respect user preferences from memory. "
                + "When the user says 'remember' or expresses a clear preference, extract it as a memory.");
    }

    /**
     * Drive the conversation until the model stops requesting tools.
     *
     * <p>The history is mutated in place — the assistant turn and the
     * tool-result turn for each iteration are appended.
     */
    public AiMessage run(List<ChatMessage> history) {
        AiMessage last;
        // s09: save a pre-compression snapshot for memory extraction fidelity
        List<ChatMessage> preCompressSnapshot = new ArrayList<>(history);

        // s09: inject relevant memory content into the last user turn
        if (memory != null && !history.isEmpty()) {
            String memories = memory.loadMemories(history);
            if (!memories.isEmpty()) {
                // Find the last UserMessage and prepend the memories
                for (int i = history.size() - 1; i >= 0; i--) {
                    if (history.get(i) instanceof UserMessage um) {
                        String text = um.singleText();
                        history.set(i, UserMessage.from(memories + "\n\n" + text));
                        break;
                    }
                }
            }
        }

        while (true) {
            // s05: nag reminder — if the model hasn't called todo_write for
            // NAG_THRESHOLD turns, inject a <reminder> user message and
            // reset the counter so we don't nag again immediately.
            if (roundsSinceTodo >= NAG_THRESHOLD) {
                history.add(UserMessage.from(NAG_REMINDER_TEXT));
                roundsSinceTodo = 0;
            }

            // s08: run the cheap preprocessors (L3 → L1 → L2) and the
            // expensive L4 summary if size is still over threshold.
            if (compactor != null) {
                compactor.preProcess(history);
                compactor.compactIfNeeded(history);
            }

            List<ChatMessage> messages = new ArrayList<>();
            messages.add(system);
            messages.addAll(history);

            ChatRequest request = ChatRequest.builder()
                    .messages(messages)
                    .toolSpecifications(toolSpecs)
                    .build();

            StreamingPrinter printer = new StreamingPrinter();
            try {
                model.chat(request, printer);
            } catch (RuntimeException e) {
                // s08: reactive compact on prompt_too_long
                if (compactor != null && isPromptTooLong(e)) {
                    System.out.println("[reactive compact]");
                    history.clear();
                    history.addAll(compactor.reactiveCompact(messages));
                    continue;
                }
                throw e;
            }
            ChatResponse response = printer.future().join();
            AiMessage aiMessage = response.aiMessage();
            history.add(aiMessage);
            last = aiMessage;

            FinishReason finish = response.metadata().finishReason();

            roundsSinceTodo++;
            // s09 no longer resets on todo_write (tool not in spec) — nag is a
            // vestige of s05. The s09 tool set has no todo_write, so nag never
            // resets mid-loop. We keep the counter for backwards compat.

            if (finish != FinishReason.TOOL_EXECUTION) {
                // s09: extract memories + consolidate after the loop ends
                // (using the pre-compression snapshot for full fidelity)
                if (memory != null) {
                    int extracted = memory.extract(preCompressSnapshot);
                    if (extracted > 0) {
                        System.out.println("[Memory: extracted " + extracted + " new memories]");
                    }
                    int consolidated = memory.consolidate();
                    if (consolidated > 0) {
                        System.out.println("[Memory: consolidated -> " + consolidated + " memories]");
                    }
                }
                // s04: trigger Stop hooks; non-null result forces continuation
                String continueMessage = hooks.triggerStop(history);
                if (continueMessage != null) {
                    history.add(UserMessage.from(continueMessage));
                    continue;
                }
                return last;
            }

            List<ToolExecutionResultMessage> results = executeRequests(aiMessage.toolExecutionRequests(), history);
            // Anthropic expects tool results to be returned as separate user-role messages.
            history.addAll(results);
        }
    }

    private static boolean isPromptTooLong(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return msg.contains("prompt_too_long") || msg.contains("too many tokens");
    }

    private List<ToolExecutionResultMessage> executeRequests(List<ToolExecutionRequest> requests,
                                                              List<ChatMessage> history) {
        if (requests == null || requests.isEmpty()) {
            return Collections.emptyList();
        }
        List<ToolExecutionResultMessage> results = new ArrayList<>(requests.size());
        for (ToolExecutionRequest req : requests) {
            System.out.println(YELLOW + "> " + req.name() + RESET);

            Map<String, Object> args = parseArguments(req.arguments());

            // s08: the `compact` tool triggers an in-place compact_history
            // (replaces history with the LLM summary + ends the current turn).
            if ("compact".equals(req.name())) {
                if (compactor != null) {
                    System.out.println("[auto compact]");
                    List<ChatMessage> summary = compactor.compactHistory(history);
                    results.add(ToolExecutionResultMessage.from(req,
                            "[Compacted. Conversation history has been summarized.]"));
                    history.clear();
                    history.addAll(summary);
                } else {
                    results.add(ToolExecutionResultMessage.from(req,
                            "Error: no compactor configured"));
                }
                continue;
            }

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
