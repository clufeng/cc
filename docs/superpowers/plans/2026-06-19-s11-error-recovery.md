# s11 Error Recovery — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Wrap the LLM call in three recovery paths so the agent self-heals from the most common API errors instead of crashing. Path 1 = `max_tokens` truncation (escalate once, then continuation prompt up to 3×). Path 2 = `prompt_too_long` (reactive compact once, then exit). Path 3 = 429 / 529 (exponential backoff with jitter, fallback model after 3 consecutive 529). The teaching example covers only 3 of CC's 13+ reason codes — the most common ones.

**Architecture:** Self-contained s11 package under `com.hb.cc.s11`. Reuses s10's `PathSafety`, `ToolHandler`, `StreamingPrinter`, `SystemPromptBuilder`, `Tools` (3 tools) verbatim by copying. Adds three new classes for the recovery layer:
- `RecoveryState` — mutable per-loop state: `has_escalated`, `recovery_count`, `consecutive_529`, `has_attempted_reactive_compact`, `current_model`
- `RetryPolicy` — pure functions: `retryDelay(attempt)`, `isTransient(Throwable)`, `isPromptTooLong(Throwable)`
- `ReactiveCompact` — pure function: tail-retain last N messages with a synthetic user prompt

The `AgentLoop` constructor gains a `String fallbackModelId` and an `int maxTokens` field. The LLM call is wrapped in `try { ... } catch (Throwable)` — three branches: prompt-too-long → reactive compact + continue; transient → already handled inside retry helper; other → log + exit. `max_tokens` truncation is checked BEFORE appending the response to `history`, matching the Python teaching example exactly.

**Tech Stack:** Java 17, Maven 3.9, langchain4j-anthropic 1.16.2, JUnit 5.11.3. No new dependencies.

---

## File Structure

| File | Role |
|---|---|
| `src/main/java/com/hb/cc/s11/Main.java` | REPL — like s10, but reads `FALLBACK_MODEL_ID` env var |
| `src/main/java/com/hb/cc/s11/AgentLoop.java` | Loop. Wraps LLM call with recovery (was: bare streaming call) |
| `src/main/java/com/hb/cc/s11/RecoveryState.java` | NEW — mutable per-loop state |
| `src/main/java/com/hb/cc/s11/RetryPolicy.java` | NEW — pure functions: delay, classify exception |
| `src/main/java/com/hb/cc/s11/ReactiveCompact.java` | NEW — tail retention helper |
| `src/main/java/com/hb/cc/s11/SystemPromptBuilder.java` | COPIED from s10 |
| `src/main/java/com/hb/cc/s11/Tools.java` | COPIED from s10 (3 tools unchanged) |
| `src/main/java/com/hb/cc/s11/PathSafety.java` | COPIED from s10 |
| `src/main/java/com/hb/cc/s11/ToolHandler.java` | COPIED from s10 |
| `src/main/java/com/hb/cc/s11/StreamingPrinter.java` | COPIED from s10 |
| `src/test/java/com/hb/cc/s11/RecoveryStateTest.java` | NEW — counter semantics |
| `src/test/java/com/hb/cc/s11/RetryPolicyTest.java` | NEW — delay formula + classify |
| `src/test/java/com/hb/cc/s11/ReactiveCompactTest.java` | NEW — tail retention |
| `src/test/java/com/hb/cc/s11/AgentLoopTest.java` | NEW — max_tokens escalation, prompt_too_long, transient retry |
| `src/test/java/com/hb/cc/s11/SystemPromptBuilderTest.java` | COPIED from s10 |
| `src/test/java/com/hb/cc/s11/ToolsTest.java` | COPIED from s10 |
| `src/test/java/com/hb/cc/s11/PathSafetyTest.java` | COPIED from s10 |
| `docs/superpowers/plans/2026-06-19-s11-error-recovery.md` | This plan |
| `doc/s11_error_recovery/README.java.md` | Java-specific run guide |

---

## API Contracts

```java
public final class RecoveryState {
    boolean hasEscalated = false;
    int recoveryCount = 0;
    int consecutive529 = 0;
    boolean hasAttemptedReactiveCompact = false;
    String currentModel;                 // mutable; primary → fallback on switch

    RecoveryState(String primaryModel);
    /** Attempt to switch to fallbackModel. Returns true if switch happened. */
    boolean switchToFallback(String fallbackModel, int maxConsecutive529);
}

public final class RetryPolicy {
    static final int MAX_RETRIES = 10;
    static final int BASE_DELAY_MS = 500;
    static final int MAX_DELAY_MS = 32000;
    static final double JITTER_RATIO = 0.25;

    /** Exponential backoff with jitter. Capped at 32s. */
    static double retryDelay(int attempt);

    /** 429 / rate-limit detection by class name + message. */
    static boolean isRateLimit(Throwable e);

    /** 529 / overloaded detection by class name + message. */
    static boolean isOverloaded(Throwable e);

    /** prompt_too_long / context_length_exceeded detection. */
    static boolean isPromptTooLong(Throwable e);

    /** 429 OR 529. */
    static boolean isTransient(Throwable e);
}

public final class ReactiveCompact {
    static final int TAIL = 5;
    static final String SYNTHETIC_USER =
            "[Reactive compact] Earlier conversation trimmed. Continue from where you left off.";

    /** Return a new list with a synthetic user prompt prepended + last TAIL messages. */
    static List<ChatMessage> apply(List<ChatMessage> messages);
}
```

The `AgentLoop.run` flow matches the Python `agent_loop` exactly:

```
while (true) {
    try {
        response = retryTransient(() -> streaming.chat(request, printer))
    } catch (Throwable e) {
        if (RetryPolicy.isPromptTooLong(e) && !state.hasAttemptedReactiveCompact) {
            history = ReactiveCompact.apply(history);
            state.hasAttemptedReactiveCompact = true;
            continue;
        }
        // Unrecoverable: append [Error] message + return
        history.add(errorAiMessage(e));
        return;
    }

    // Path 1: max_tokens BEFORE appending to history
    if (finishReason == MAX_TOKENS) {
        if (!state.hasEscalated) {
            maxTokens = ESCALATED_MAX_TOKENS;
            state.hasEscalated = true;
            continue;            // retry same request, history unchanged
        }
        history.add(response.aiMessage);   // save truncated output
        if (state.recoveryCount < MAX_CONTINUATIONS) {
            history.add(UserMessage.from(CONTINUATION_PROMPT));
            state.recoveryCount++;
            continue;
        }
        return;                 // recovery limit reached
    }

    // Normal: append assistant response
    history.add(response.aiMessage);

    if (finishReason != TOOL_EXECUTION) return;

    // Tool execution (unchanged from s10)
    results = executeRequests(aiMessage.toolExecutionRequests());
    history.addAll(results);

    // Rebuild context + system prompt (unchanged from s10)
}
```

---

## Bite-Sized Tasks

### Task 1 — Scaffold s11 from s10

- [ ] Copy `s10/{PathSafety,ToolHandler,StreamingPrinter,SystemPromptBuilder}.java` → `s11/` (rewrite package)
- [ ] Copy `s10/{Tools}.java` → `s11/` (rewrite package)
- [ ] Copy `s10/{AgentLoop,Main}.java` → `s11/` (rewrite package) — modified later
- [ ] Copy test files → `s11/test/` (rewrite package)
- [ ] Update pom.xml `mainClass` → `com.hb.cc.s11.Main`
- [ ] `mvn -q test -Dtest='com.hb.cc.s11.*Test'` — copied tests pass

### Task 2 — RED: `RecoveryStateTest` + `RetryPolicyTest` + `ReactiveCompactTest`

- [ ] `RecoveryStateTest`: 5 tests covering default state, `switchToFallback` increments 529 counter and switches after threshold, no-op when null fallback, resets 529 on switch
- [ ] `RetryPolicyTest`: 9 tests covering `retryDelay` formula (exponential, cap, jitter range), `isRateLimit`/`isOverloaded`/`isPromptTooLong` positive + negative cases, `isTransient` combines the first two
- [ ] `ReactiveCompactTest`: 4 tests covering empty input, short input kept whole, tail retention, synthetic user prompt prepended
- [ ] `mvn -q test-compile` — fails (RED signal)

### Task 3 — GREEN: `RecoveryState`, `RetryPolicy`, `ReactiveCompact`

- [ ] Create the three classes
- [ ] `mvn -q test -Dtest='com.hb.cc.s11.{RecoveryState,RetryPolicy,ReactiveCompact}Test'` — all pass

### Task 4 — Wire recovery into `AgentLoop`

- [ ] AgentLoop constructor adds `String fallbackModelId, int maxTokens` (defaults: null, 8000)
- [ ] New `RecoveryState` field
- [ ] `run()` wraps streaming call in `try/catch`
- [ ] `MAX_TOKENS` branch added BEFORE `history.add(aiMessage)` with the two-phase escalate-then-continue logic
- [ ] Add `retryTransient(RunnableFn fn)` helper inside AgentLoop — calls `fn.execute()`, on `isTransient` exception waits `retryDelay` and increments `state.consecutive529`; on `isOverloaded` may call `state.switchToFallback`; non-transient re-throws. (Exposed as package-private for testing.)
- [ ] `mvn -q test -Dtest='AgentLoopTest'` — RED: writes still need to land

### Task 5 — RED: `AgentLoopTest`

- [ ] Add a fake `StreamingChatModel` that returns a sequence of responses (max_tokens → tool_use → end_turn, or prompt_too_long, or 529)
- [ ] `maxTokens_firstOccurrence_escalatesAndRetriesWithoutAppendingHistory`
- [ ] `maxTokens_secondOccurrence_appendsTruncatedOutputAndAddsContinuationPrompt`
- [ ] `maxTokens_thirdContinuation_recoveryCountThree_continues`
- [ ] `maxTokens_fourthContinuation_exits`
- [ ] `promptTooLong_firstTime_runsReactiveCompactAndRetries`
- [ ] `promptTooLong_secondTime_exitsWithErrorMessage`
- [ ] `transient_429_retriesWithBackoff`
- [ ] `transient_529_threeConsecutive_switchesToFallbackModel`
- [ ] `mvn -q test-compile` — fails

### Task 6 — GREEN: finish wiring

- [ ] Make all AgentLoopTest cases pass
- [ ] `mvn -q test -Dtest='com.hb.cc.s11.AgentLoopTest'` — green

### Task 7 — Wire `Main`

- [ ] Read `FALLBACK_MODEL_ID` env var (optional)
- [ ] Pass to `AgentLoop` constructor
- [ ] Update banner to "s11: Error Recovery — three recovery paths + exponential backoff"
- [ ] `mvn -q test` — all green

### Task 8 — Verify

- [ ] `mvn test` → exit 0
- [ ] All regression tests (s02..s10) still pass
- [ ] New s11 test count: `RecoveryStateTest 5 + RetryPolicyTest 9 + ReactiveCompactTest 4 + AgentLoopTest 8 = 26` (plus the 24 copied from s10)

### Task 9 — Commit

- [ ] `chore(s11): scaffold s11 package by copying minimal s10 base`
- [ ] `feat(s11): add RetryPolicy, RecoveryState, ReactiveCompact`
- [ ] `test(s11): cover RecoveryState, RetryPolicy, ReactiveCompact`
- [ ] `feat(s11): wire three recovery paths into AgentLoop`
- [ ] `test(s11): cover max_tokens escalation, prompt_too_long reactive compact, transient retry`
- [ ] `docs(s11): add implementation plan and Java README`

---

## Self-Review

**Spec coverage:** All three recovery paths, all five RecoveryState counters, all four RetryPolicy classifiers, all four ReactiveCompact behaviors, plus eight AgentLoopTest scenarios covering happy path and each failure mode.

**Placeholders:** None. ✅

**Type consistency:** `RecoveryState` mutable plain class, `RetryPolicy` static utility, `ReactiveCompact` static utility. `Map<String,Object>` for context (carried from s10). `String` for fallbackModel. ✅

**Genuine TDD:** Tasks 2 and 5 are pure RED (compilation failures). Tasks 3 and 6 turn them green. The retry helper in Task 4 is exposed package-private so the AgentLoopTest can inject transient failures.

**Java-specific considerations:**
- `FinishReason.MAX_TOKENS` (langchain4j) maps to Python's `stop_reason == "max_tokens"`.
- `FinishReason.TOOL_EXECUTION` is what the model returns when it produced tool calls (not `STOP`).
- `FinishReason.STOP` is the normal end of conversation.
- The streaming chat may throw `IllegalStateException` (network), `RuntimeException` (provider error). We catch `Throwable` to be safe and classify by message text.
- The langchain4j `AnthropicStreamingChatModel` exposes `maxTokens` per request, NOT globally — we rebuild `ChatRequest` each turn with the (possibly escalated) `maxTokens`.

This is the tenth station. Workflow consistent with s02-s10.