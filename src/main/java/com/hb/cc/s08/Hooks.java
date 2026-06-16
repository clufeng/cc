package com.hb.cc.s08;

import dev.langchain4j.data.message.ChatMessage;

import java.util.List;
import java.util.Map;

/**
 * Hook type catalogue for s04.
 *
 * <p>Four events cover the full agent cycle. Each event has its own
 * functional interface so callbacks don't have to deal with {@code Object...}
 * — the registry in {@link HookRegistry} takes a {@code Class<T>} parameter
 * and casts each registered hook to the requested type.
 */
public final class Hooks {

    private Hooks() {}

    public enum Event { UserPromptSubmit, PreToolUse, PostToolUse, Stop }

    /** Triggered after user input, before the LLM is called. */
    @FunctionalInterface
    public interface UserPromptSubmitHook extends Hook {
        void onSubmit(String query);
    }

    /**
     * Triggered before each tool call. Return non-null to block the call;
     * the returned string is sent back to the model as a tool result.
     */
    @FunctionalInterface
    public interface PreToolUseHook extends Hook {
        String beforeTool(String toolName, Map<String, Object> args);
    }

    /** Triggered after each tool call, with the handler's output. */
    @FunctionalInterface
    public interface PostToolUseHook extends Hook {
        void afterTool(String toolName, Map<String, Object> args, String output);
    }

    /**
     * Triggered when the loop is about to exit. Return non-null to force
     * continuation — the returned string is injected as a user message
     * and the loop restarts.
     */
    @FunctionalInterface
    public interface StopHook extends Hook {
        String beforeStop(List<ChatMessage> history);
    }

    /**
     * Common supertype so the {@link HookRegistry} can hold callbacks of
     * all four event types in the same map. The registry casts each to
     * the requested functional interface at trigger time.
     */
    public interface Hook {
    }
}
