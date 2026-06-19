# s11: Error Recovery — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s11
focuses on the agent's three self-healing paths when API calls fail:
truncation, context overflow, and transient rate-limiting.

Package: `com.hb.cc.s11`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s11.Main
src/main/java/com/hb/cc/s11/
  ├── Main.java              # REPL — reads FALLBACK_MODEL_ID env var (optional)
  ├── AgentLoop.java         # Loop. Wraps LLM call with three recovery paths.
  ├── RecoveryState.java     # NEW — per-loop counters + model switch
  ├── RetryPolicy.java       # NEW — exponential backoff + exception classification
  ├── ReactiveCompact.java   # NEW — tail-retain + synthetic user prompt
  ├── SystemPromptBuilder.java # (carried from s10)
  ├── Tools.java             # 3 tools (unchanged from s10)
  ├── PathSafety.java        # (copied from s10)
  ├── ToolHandler.java       # (copied from s10)
  └── StreamingPrinter.java  # (copied from s10)
src/test/java/com/hb/cc/s11/
  ├── RecoveryStateTest.java     # 5 tests
  ├── RetryPolicyTest.java       # 17 tests
  ├── ReactiveCompactTest.java   # 4 tests
  ├── AgentLoopTest.java         # 7 tests
  ├── SystemPromptBuilderTest.java # 10 tests (carried from s10)
  ├── ToolsTest.java             # 10 tests
  └── PathSafetyTest.java        # 4 tests
docs/superpowers/plans/2026-06-19-s11-error-recovery.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s11.*`) |
|---|---|
| `RecoveryState` | `RecoveryState` — mutable per-loop state |
| `with_retry(fn, state)` | `AgentLoop.callWithRetry(req, printer, state)` |
| `retry_delay(attempt)` | `RetryPolicy.retryDelay(attempt)` |
| `is_prompt_too_long_error(e)` | `RetryPolicy.isPromptTooLong(e)` |
| `is_overloaded(e)` / `is_rate_limit(e)` | `RetryPolicy.isOverloaded(e)` / `isRateLimit(e)` |
| `reactive_compact(messages)` | `ReactiveCompact.apply(messages)` |
| `agent_loop` with try/except + continue | `AgentLoop.run(history)` |
| `max_tokens` check before append | `if (finish == FinishReason.LENGTH)` branch |
| `CONTINUATION_PROMPT` | `AgentLoop.CONTINUATION_PROMPT` |
| `FALLBACK_MODEL_ID` env var | `FALLBACK_MODEL_ID` env var |

---

## Three recovery paths

| Path | Trigger | Action |
|---|---|---|
| 1 — Truncation | `FinishReason.LENGTH` | First occurrence: bump `maxTokens` 8K → 64K, retry **without** appending. After escalation: append truncated text + continuation prompt, up to 3 times. |
| 2 — Context overflow | `RetryPolicy.isPromptTooLong(e)` | Reactive compact (tail-retain last 5 + synthetic user prompt) **once**, retry. After that, append `[Error]` message and exit. |
| 3 — Transient (429 / 529) | `RetryPolicy.isTransient(e)` | Exponential backoff with jitter: `min(500 × 2^attempt, 32_000) ms` + up to 25% random jitter. Up to 10 retries. On 3 consecutive 529 → switch to `FALLBACK_MODEL_ID` (if set). |

### Two-phase truncation handling

The teaching example follows the CC pattern exactly:

```
Phase 1 (first max_tokens):  drop truncated text, retry with 64K
Phase 2 (still truncated):    save truncated text + inject continuation prompt (up to 3 times)
Phase 3 (recovery limit):     exit with the truncated text in history
```

The Python source appends the truncated text on the first escalation too — but our Java port keeps the cleaner CC behavior (drop on first escalation, append on continuation). Both are reasonable; the teaching example prefers the cleaner behavior because it makes recovery easier to reason about.

### Backoff formula

```
delay_seconds = min(500 × 2^attempt, 32_000) / 1000 + jitter
where jitter = random(0, 0.25 × delay_seconds)
```

| Attempt | Base (ms) | + Jitter range |
|---|---|---|
| 1 | 500 | 0–125 |
| 2 | 1000 | 0–250 |
| 4 | 4000 | 0–1000 |
| 7+ | 32000 (cap) | 0–8000 |

### Fallback model switch

After 3 consecutive 529 errors, the loop switches `state.currentModel` from primary to `FALLBACK_MODEL_ID` and resets the counter. The change is local to the loop — the underlying `StreamingChatModel` instance is unchanged (the teaching version doesn't actually rebuild the model with the new name; CC's real implementation does). The `state.currentModel` field is exposed for future use.

---

## What's preserved from s10

- The streaming chat pipeline (`StreamingPrinter` + `SystemPromptBuilder` + 3-tool dispatch).
- The section-based prompt assembly (4 sections: identity, tools, workspace, memory).
- The cache-on-unchanged-context pattern for system prompt.
- `PathSafety` rejects paths escaping the workdir.

## What's added

- `RetryPolicy`, `RecoveryState`, `ReactiveCompact` — three new classes.
- `AgentLoop` constructor gains `String fallbackModelId, int maxTokens`.
- `AgentLoop.run` wraps the streaming call in `try/catch` with three branches.
- `AgentLoop.callWithRetry` (package-private for testing) handles Path 3.

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export FALLBACK_MODEL_ID=claude-haiku-4-5
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s11.Main)
```

## Try it

```
s11 >> Read README.md
   ... (normal completion)

s11 >> Generate a very long code file
   ... (if the model truncates, look for "[max_tokens] escalating 8000 -> 64000"
        in the output, then "[max_tokens] continuation 1/3", etc.)

s11 >> Quickly do 50 reads in a row to bloat context
   ... (if the model rejects as too long, look for "[reactive compact]"
        and the conversation resumes with last 5 messages + synthetic prompt)

s11 >> (if your network blips during a call)
   ... (look for "[429 rate limit] retry 1/10, wait 0.5s", with backoff)
```

---

## Notes on the design

- **CompletionException unwrap**: langchain4j wraps streaming errors in `CompletableFuture.completeExceptionally(t)` — when `future.join()` is called, the exception comes out wrapped in `CompletionException`. The retry helper unwraps it before classification so `isRateLimit` / `isOverloaded` can match by message text.

- **Truncation append on first escalation**: the Python teaching example appends the truncated text on the first escalation; we don't. CC's actual behavior is the other way (drop on first escalation). Both are reasonable; we chose the CC version because it makes the history cleaner for testing.

- **Per-call StreamingPrinter**: a fresh `StreamingPrinter` is constructed for each retry attempt. The previous one's future is left dangling (it's a single-use object per the s02 streaming design).

- **No actual model switch on 529**: the loop tracks `state.currentModel` symbolically — it doesn't swap out the underlying `AnthropicStreamingChatModel` instance. The teaching version is explicit about this being a placeholder for the real CC implementation, which rebuilds the client with the new model name.

- **No LLM-based compaction**: `ReactiveCompact` keeps the last 5 messages verbatim, not a summarized version. Real CC generates a summary via LLM at this point; s08 already covers the LLM-based compaction path, so s11 keeps the example simple.

---

## Test summary

| Class | Tests | Notes |
|---|---|---|
| `RecoveryStateTest` | 5 | counter defaults, fallback switch + threshold + null |
| `RetryPolicyTest` | 17 | backoff formula + cap + jitter range, all 3 classifiers |
| `ReactiveCompactTest` | 4 | empty / short / long / synthetic prompt |
| `AgentLoopTest` | 7 | max_tokens 1st/2nd/limit, prompt_too_long 1st/2nd, transient 429/529 |
| `SystemPromptBuilderTest` | 10 | (carried from s10) |
| `ToolsTest` | 10 | (carried from s10) |
| `PathSafetyTest` | 4 | (carried from s10) |
| **s11 total** | **57** | (26 new + 24 copies + 7 AgentLoopTest) |

Plus regression for s02..s10: 503 tests. **Grand total: 560 tests, 0 failures.**