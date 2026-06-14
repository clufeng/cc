package com.hb.cc.s04;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link HookRegistry}: register, trigger, ordering,
 * first-non-null short-circuit, event isolation, and hasHooks.
 *
 * <p>Written first (RED). Production code is added only after these tests
 * are confirmed to fail to compile.
 */
class HookRegistryTest {

    @Test
    void registerThenTrigger_invokesHook() {
        HookRegistry hooks = new HookRegistry();
        List<String> called = new ArrayList<>();
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (name, args) -> {
            called.add(name);
            return null;
        });
        String result = hooks.triggerPreToolUse("bash", Map.of("command", "ls"));
        assertNull(result, "no hook returned non-null, so result must be null");
        assertEquals(List.of("bash"), called);
    }

    @Test
    void trigger_returnsNullWhenNoHooksRegistered() {
        HookRegistry hooks = new HookRegistry();
        String result = hooks.triggerPreToolUse("bash", Map.of("command", "ls"));
        assertNull(result);
    }

    @Test
    void trigger_invokesAllRegisteredHooksInOrder() {
        HookRegistry hooks = new HookRegistry();
        List<String> order = new ArrayList<>();
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> { order.add("first"); return null; });
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> { order.add("second"); return null; });
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> { order.add("third"); return null; });

        hooks.triggerPreToolUse("x", Map.of());

        assertEquals(List.of("first", "second", "third"), order);
    }

    @Test
    void trigger_returnsFirstNonNullFromPreToolUseHook() {
        HookRegistry hooks = new HookRegistry();
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> null);
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> "BLOCKED");
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> "should not run");

        List<String> calls = new ArrayList<>();
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> { calls.add("after-block"); return null; });

        String result = hooks.triggerPreToolUse("bash", Map.of("command", "rm /"));

        assertEquals("BLOCKED", result);
        // The third hook should NOT have run (short-circuit).
        // The fourth hook (after-block) should also NOT have run.
        assertEquals(List.of(), calls);
    }

    @Test
    void trigger_separateEventsAreIsolated() {
        HookRegistry hooks = new HookRegistry();
        List<String> calls = new ArrayList<>();
        hooks.register(Hooks.Event.UserPromptSubmit,
                (Hooks.UserPromptSubmitHook) q -> calls.add("UserPrompt:" + q));
        hooks.register(Hooks.Event.PreToolUse,
                (Hooks.PreToolUseHook) (n, a) -> { calls.add("PreTool:" + n); return null; });
        hooks.register(Hooks.Event.PostToolUse,
                (Hooks.PostToolUseHook) (n, a, o) -> calls.add("PostTool:" + n));

        hooks.triggerUserPromptSubmit("hello");
        hooks.triggerPreToolUse("read_file", Map.of("path", "x"));
        hooks.triggerPostToolUse("read_file", Map.of("path", "x"), "x content");

        assertEquals(List.of("UserPrompt:hello", "PreTool:read_file", "PostTool:read_file"), calls);
    }

    @Test
    void hasHooks_trueAfterRegister_falseOtherwise() {
        HookRegistry hooks = new HookRegistry();
        assertFalse(hooks.hasHooks(Hooks.Event.PreToolUse));
        hooks.register(Hooks.Event.PreToolUse, (Hooks.PreToolUseHook) (n, a) -> null);
        assertTrue(hooks.hasHooks(Hooks.Event.PreToolUse));
        assertFalse(hooks.hasHooks(Hooks.Event.Stop));
    }

    @Test
    void postToolUseHookReceivesOutput() {
        HookRegistry hooks = new HookRegistry();
        List<String> seen = new ArrayList<>();
        hooks.register(Hooks.Event.PostToolUse, (Hooks.PostToolUseHook) (n, a, out) -> seen.add(out));

        hooks.triggerPostToolUse("read_file", Map.of("path", "x.txt"), "the file contents");

        assertEquals(List.of("the file contents"), seen);
    }

    @Test
    void stopHookCanForceContinuation() {
        HookRegistry hooks = new HookRegistry();
        hooks.register(Hooks.Event.Stop,
                (Hooks.StopHook) history -> "please continue with the next step");

        String result = hooks.triggerStop(List.of());
        assertEquals("please continue with the next step", result);
    }
}
