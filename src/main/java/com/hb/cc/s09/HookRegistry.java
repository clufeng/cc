package com.hb.cc.s09;

import dev.langchain4j.data.message.ChatMessage;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Central registry for s04 hooks.
 *
 * <p>Each event has its own list of callbacks. The four trigger methods are
 * typed — no reflection, no varargs, no {@code Class<T>} generic gymnastics.
 * Casting happens at the call site where the right interface is known.
 */
public final class HookRegistry {

    private final List<Hooks.UserPromptSubmitHook> userPromptSubmitHooks = new ArrayList<>();
    private final List<Hooks.PreToolUseHook> preToolUseHooks = new ArrayList<>();
    private final List<Hooks.PostToolUseHook> postToolUseHooks = new ArrayList<>();
    private final List<Hooks.StopHook> stopHooks = new ArrayList<>();

    // ═══════════════════════════════════════════════════════════
    //  Registration
    // ═══════════════════════════════════════════════════════════

    public void register(Hooks.Event event, Hooks.Hook hook) {
        switch (event) {
            case UserPromptSubmit -> userPromptSubmitHooks.add(asUserPromptSubmit(hook));
            case PreToolUse       -> preToolUseHooks.add(asPreToolUse(hook));
            case PostToolUse      -> postToolUseHooks.add(asPostToolUse(hook));
            case Stop             -> stopHooks.add(asStop(hook));
        }
    }

    public boolean hasHooks(Hooks.Event event) {
        return switch (event) {
            case UserPromptSubmit -> !userPromptSubmitHooks.isEmpty();
            case PreToolUse       -> !preToolUseHooks.isEmpty();
            case PostToolUse      -> !postToolUseHooks.isEmpty();
            case Stop             -> !stopHooks.isEmpty();
        };
    }

    // ═══════════════════════════════════════════════════════════
    //  Triggers — one typed method per event
    // ═══════════════════════════════════════════════════════════

    public void triggerUserPromptSubmit(String query) {
        for (Hooks.UserPromptSubmitHook h : userPromptSubmitHooks) {
            h.onSubmit(query);
        }
    }

    /**
     * Returns the first non-null result (i.e. the first hook that blocks
     * the call), or null if all hooks allowed it.
     */
    public String triggerPreToolUse(String toolName, Map<String, Object> args) {
        for (Hooks.PreToolUseHook h : preToolUseHooks) {
            String result = h.beforeTool(toolName, args);
            if (result != null) return result;
        }
        return null;
    }

    public void triggerPostToolUse(String toolName, Map<String, Object> args, String output) {
        for (Hooks.PostToolUseHook h : postToolUseHooks) {
            h.afterTool(toolName, args, output);
        }
    }

    /**
     * Returns the first non-null result (i.e. the first hook that forces
     * continuation), or null if all hooks allowed the loop to stop.
     */
    public String triggerStop(List<ChatMessage> history) {
        for (Hooks.StopHook h : stopHooks) {
            String result = h.beforeStop(history);
            if (result != null) return result;
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════
    //  Cast helpers — these WILL throw ClassCastException if a hook
    //  is registered under the wrong event; fail-fast is the right
    //  behaviour for a teaching example.
    // ═══════════════════════════════════════════════════════════

    private static Hooks.UserPromptSubmitHook asUserPromptSubmit(Hooks.Hook h) {
        if (h instanceof Hooks.UserPromptSubmitHook typed) return typed;
        throw new IllegalArgumentException(
                "Hook " + h.getClass().getName() + " is not a UserPromptSubmitHook");
    }

    private static Hooks.PreToolUseHook asPreToolUse(Hooks.Hook h) {
        if (h instanceof Hooks.PreToolUseHook typed) return typed;
        throw new IllegalArgumentException(
                "Hook " + h.getClass().getName() + " is not a PreToolUseHook");
    }

    private static Hooks.PostToolUseHook asPostToolUse(Hooks.Hook h) {
        if (h instanceof Hooks.PostToolUseHook typed) return typed;
        throw new IllegalArgumentException(
                "Hook " + h.getClass().getName() + " is not a PostToolUseHook");
    }

    private static Hooks.StopHook asStop(Hooks.Hook h) {
        if (h instanceof Hooks.StopHook typed) return typed;
        throw new IllegalArgumentException(
                "Hook " + h.getClass().getName() + " is not a StopHook");
    }
}
