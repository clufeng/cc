# s20: Comprehensive Agent — Java/Maven port

> Folds **all 19 prior mechanisms** into one comprehensive harness
> loop. This is the final teaching station. The Java port's s19
> already has the bulk of the work: tools, permissions, hooks, todo,
> subagent, skills, compaction, memory, prompt assembly, error
> recovery, task graph, background tasks, cron, teams, protocols,
> autonomous agents, worktrees, MCP. What's *new* in s20 is the
> specific integration of three things that are present individually
> but not wired together:
>
> 1. **`compact` as a real tool** (s08) the model can call mid-loop
>    to trigger immediate history compression
> 2. **Error-recovery wrapper** (s11) that retries on 429/529 with
>    exponential backoff and escalates max_tokens on
>    `stop_reason=max_tokens`, with a fall-back to reactive_compact
>    when the conversation outgrows the model's context
> 3. **Todo nudge** — every 3 turns without a `todo_write`, inject a
>    `<reminder>Update your todos.</reminder>` message so the model
>    doesn't lose the plot
>
> Plus the canonical s20 refactor: **add `edit_file` and `glob` to
> `Tools`** (so the Lead has 6 file/shell tools, not 3), and rename
> the prompt to `s20 >>`.

## Problem

By s19 we have 21 Lead tools, 8 teammate sub-tools, 4 background
threads (REPL, scheduler, queue processor, teammates), and a fully
dynamic tool pool. The next step in the Python teaching example is
to wire the **recovery + compaction + nudge** controls so the loop
behaves well under load:

- Without `compact` the model has to wait until context is over
  `CONTEXT_LIMIT` to ask for compaction — but it should be able to
  proactively say "I've been doing a lot, let's compact."
- Without `with_retry`, transient 429/529 errors kill the loop
  instead of waiting it out.
- Without max_tokens escalation, the model just truncates its
  response — escalation doubles max_tokens, the model can finish its
  thought, and only then we ask "is this complete? continue."
- Without the todo nudge, after 3 tool dispatches without a
  `todo_write`, the model loses track of its plan.

## Approach (matches Python teaching example exactly)

| Layer | What it does | Why |
|---|---|---|
| **`edit_file` and `glob` in `Tools`** | Add 2 new file tools to the Lead's basic pool. edit_file: replace exact text once. glob: find files matching a pattern. | s19 had only bash/read_file/write_file. The Python teaching example has the full set. |
| **`compact` Lead tool** | A tool that triggers `compactHistory` mid-loop and returns a `[Compacted. Continue with summarized context.]` user message. The AgentLoop checks the tool name and short-circuits the rest of the batch. | Lets the model drive compaction. s19 has compaction on the *caller's* side (every turn) but no tool for the model to call. |
| **`todo_write` Lead tool** | Updates an in-memory todos list. Resets the rounds-since-todo counter so the next nudge waits 3 turns. | s19 has TodoWrite (`s05`) but the agent loop doesn't track "how long since last todo_write?" |
| **`load_skill` Lead tool** | Reads a `SKILL.md` file from `skills/<name>/SKILL.md` and returns its content. Front-matter YAML is parsed; description is taken from there. | s19 doesn't have this; the Lead can only know about its catalog, not load one. |
| **`task` Lead tool** | Spawns a sub-agent: a fresh thread, fresh model call, fixed sub-tools (5 file tools), returns the final text. | s19 doesn't have this; the Lead has teammates but not the lighter "sub-agent" pattern. |
| **`RecoveryState`** | Tracks `has_escalated`, `recovery_count`, `consecutive_529`, `has_attempted_reactive_compact`, `current_model`. Reset per user turn. | s19 has no state for retries; the loop just dies on the first 429. |
| **`with_retry(fn, state)`** | Wraps the model call. On 429, exponential backoff up to 3 attempts. On 529, same; if 2 consecutive, swap to `FALLBACK_MODEL_ID` if set. | The Python retries on `ratelimit` and `overloaded` exceptions. Java has the same patterns in langchain4j's `AnthropicStreamingChatModel`. |
| **`isPromptTooLongError(Throwable)`** | Returns true if the message contains "prompt is too long" or "context_length" or "max_context_window". | Detect when to fall back to reactive compact. |
| **`micro_compact` / `snip_compact`** | Walk `messages` and (a) replace long-ago tool_result content with `[Earlier tool result compacted. Re-run if needed.]`, (b) drop a middle range of messages with a `[snipped N messages]` placeholder. | s19 has compaction only when estimateSize > CONTEXT_LIMIT. s20 layers in cheaper first-line compression so the model API call stays under limit most of the time. |
| **`tool_result_budget`** | If the LAST user message's tool_result blocks sum to > 200KB, persist each oversized block to `.task_outputs/tool-results/<id>.txt` and replace with a `<persisted-output>` summary. | Cheap pre-emptive trim — no model call needed. |
| **`reactive_compact`** | When the model call fails with prompt-too-long, summarize the conversation, keep the last 5 messages verbatim, drop the rest. | s19's compaction is proactive; s20 adds reactive as a fallback. |
| **max_tokens escalation** | First call uses 8000 tokens. If `stop_reason=max_tokens`, retry once with 16000. If still max_tokens, send a continuation prompt and try again (up to 2 times). | Without escalation, long reasoning chains get truncated. |
| **Todo nudge** | `roundsSinceTodo` counter; every 3 rounds without a `todo_write` dispatch, inject `<reminder>Update your todos.</reminder>` and reset counter. | The model has 3 turns of work between todo updates; after that, prompt it to re-evaluate. |

### Why a `compact` *tool* (not just an internal trigger)

In s19, compaction happens at the start of each turn when
`estimateSize(history) > CONTEXT_LIMIT`. That's a defensive policy
the **caller** enforces. The model has no way to say "I've been
doing a lot, please compact" — it would just see the conversation
grow until the next turn's defensive check kicks in.

In s20, the model can call `compact(focus="...")` and the loop will:

1. Call `compactHistory(history)` (s08's behavior — write transcript
   to disk, ask the model for a summary, replace history with the
   summary).
2. Append `[Compacted. Continue with summarized context.]` to the
   new history.
3. Skip the rest of the tool_use blocks in the current batch (a
   `compacted_now` flag in the loop body).
4. Continue to the next model turn with the trimmed history.

This is more responsive than waiting for `estimateSize > 50000` —
the model knows when it's been busy.

### Why layered compaction (micro → snip → full)

The Python teaching example's `prepare_context` runs the cheap
trims first:

```
1. tool_result_budget:        persist large outputs to disk
2. snip_compact:              drop middle range of messages
3. micro_compact:             replace old tool results
4. compact_history:           ask the model for a summary
```

Cheap layers first because they don't cost an API call. Only if
`estimateSize > CONTEXT_LIMIT` after the cheap layers do we call
the model for a summary. Java port will preserve this layering.

### Why max_tokens escalation

Anthropic's API can return `stop_reason=max_tokens` when the model
ran out of output tokens. There are two responses:

1. **Escalate**: bump max_tokens from 8000 to 16000, retry. Often
   the model can finish its thought with more room.
2. **Continue**: send a `CONTINUATION_PROMPT` user message, ask the
   model to pick up where it left off. Useful if the model was
   streaming tool_use and just didn't have room for the JSON.

Both behaviors are tried in sequence. The state machine:

```
first call (max_tokens=8000)
  → stop_reason=max_tokens
    → has_escalated? no: bump to 16000, has_escalated=true, retry
    → has_escalated? yes: send continuation, recovery_count++, retry
       → recovery_count < 2: retry
       → recovery_count >= 2: give up
```

This matches the Python's `reactive_compact`/`max_tokens` flow.

### Why the todo nudge

The model has 3 turns of leeway between `todo_write` calls. After
that, the loop injects `<reminder>Update your todos.</reminder>`
into the conversation. The model can either:
- call `todo_write` (counter resets)
- keep going and we'll nudge again in 3 more turns

This matches the Python's `rounds_since_todo` counter and
`<reminder>` injection.

## File map

### New files (s20-only)

| Path | Purpose |
|---|---|
| `src/main/java/com/hb/cc/s20/RecoveryState.java` | Holds `hasEscalated`, `recoveryCount`, `consecutive529`, `hasAttemptedReactiveCompact`, `currentModel`. |
| `src/main/java/com/hb/cc/s20/Recovery.java` | Static helpers: `withRetry(fn, state)`, `isPromptTooLongError(throwable)`, `retryDelay(attempt)`. |
| `src/main/java/com/hb/cc/s20/Compactor.java` | Static helpers: `estimateSize(messages)`, `microCompact`, `snipCompact`, `toolResultBudget`, `compactHistory`, `reactiveCompact`, `summarizeHistory`. |
| `src/main/java/com/hb/cc/s20/SkillRegistry.java` | Reads `skills/<name>/SKILL.md`. `loadSkill(name)` returns content. `listSkills()` returns catalog. |
| `src/main/java/com/hb/cc/s20/SubAgent.java` | `spawnSubAgent(description, model)` — one-shot subagent call. Returns final text. |
| `src/main/java/com/hb/cc/s20/TodoTracker.java` | In-memory list of current todos. `update(todos)` replaces; `get()` returns; `roundsSinceTodo` counter. |

### Updated files (carried from s19 with s20 changes)

| Path | s20 change |
|---|---|
| `src/main/java/com/hb/cc/s20/Tools.java` | Add `edit_file` and `glob` specs/handlers. Add `compact`, `todo_write`, `load_skill`, `task` Lead tool specs and handler delegators. |
| `src/main/java/com/hb/cc/s20/AgentLoop.java` | Add `RecoveryState state` field. `roundsSinceTodo` int. Add `compact` short-circuit in `executeRequests`. Add todo-nudge injection. Add `withRetry` wrapper around `callOnce`. Add max_tokens escalation. Reactive compact on prompt-too-long. |
| `src/main/java/com/hb/cc/s20/Main.java` | Banner: "s20: Comprehensive Agent". Prompt: "s20 >> ". Pass `FALLBACK_MODEL_ID` from env. Wire SkillRegistry, TodoTracker. |
| `src/main/java/com/hb/cc/s20/SystemPromptBuilder.java` | Same as s19 (prompt template unchanged). Add "Skills catalog" and "Current time" sections. |
| `pom.xml` | `mainClass` → `com.hb.cc.s20.Main`. |

### Carried unchanged from s19

All of these are unchanged in s20:

```
AgentLoop (skeleton), TaskTools, TeamTools, ProtocolTools,
WorktreeTools, MCPTools, CronScheduler, CronQueueProcessor,
BackgroundTasks, MessageBus, ProtocolRegistry, TeammateRunner,
TaskStore, WorktreeRegistry, PathSafety, ToolHandler,
StreamingPrinter, MCPClient, McpRegistry, MockServers,
McpToolDef, McpToolAssembler, NormalizeMcpName, Message,
TeammateRegistry, CronJob, CronExpr, CronFieldMatcher,
BackgroundTask, WorktreeEvent, Task, ProtocolState.
```

## API contracts

### `RecoveryState` (new)

```java
public final class RecoveryState {
    public boolean hasEscalated;
    public int recoveryCount;
    public int consecutive529;
    public boolean hasAttemptedReactiveCompact;
    public String currentModel;  // PRIMARY_MODEL initially

    public RecoveryState(String primaryModel) { ... }
}
```

### `Recovery.withRetry(Callable<T>, RecoveryState)` (new)

```java
public static <T> T withRetry(Callable<T> fn, RecoveryState state) {
    // 3 attempts:
    //   1. try fn(); on 429, sleep retryDelay(0); on 529, bump counter; else throw
    //   2. try fn(); on 429/529, sleep retryDelay(1)
    //   3. try fn(); if still failing, throw
    // 2 consecutive 529s → swap to FALLBACK_MODEL_ID and reset counter
}
```

### `Recovery.isPromptTooLongError(Throwable)` (new)

```java
public static boolean isPromptTooLongError(Throwable e) {
    String msg = String.valueOf(e.getMessage()).toLowerCase();
    return (msg.contains("prompt") && msg.contains("long"))
        || msg.contains("context_length_exceeded")
        || msg.contains("max_context_window");
}
```

### `Compactor` static methods (new)

```java
public final class Compactor {
    public static int estimateSize(List<ChatMessage> msgs) {
        // MAPPER.writeValueAsString sum of lengths
    }
    public static List<ChatMessage> microCompact(List<ChatMessage> msgs) {
        // Replace tool_result content > 120 chars with placeholder,
        // KEEP last 3 tool_results.
    }
    public static List<ChatMessage> snipCompact(List<ChatMessage> msgs, int max) {
        // If msgs.size() > max, drop middle range, keep head(3) + tail(max-3).
    }
    public static List<ChatMessage> toolResultBudget(List<ChatMessage> msgs) {
        // For LAST user message: if tool_result blocks > 200KB total,
        // persist each oversized one to .task_outputs/tool-results/<id>.txt
    }
    public static List<ChatMessage> compactHistory(
        List<ChatMessage> msgs, ChatModel summarizer) {
        // Write transcript, call summarizer, replace with summary user msg.
    }
    public static List<ChatMessage> reactiveCompact(
        List<ChatMessage> msgs, ChatModel summarizer) {
        // Same as compactHistory but keep last 5 messages.
    }
}
```

### `SkillRegistry` (new)

```java
public final class SkillRegistry {
    public SkillRegistry(Path skillsDir) { ... scan at construction }
    public String loadSkill(String name) {
        // Read skills/<name>/SKILL.md, return content
    }
    public String listSkills() {
        // "- name: description\n..." joined
    }
}
```

### `SubAgent.spawn(String description, ChatModel model, Path workdir)` (new)

```java
public static String spawn(String description, ChatModel model, Path workdir) {
    // One-shot subagent:
    //   messages = [user(description)]
    //   for up to 30 turns:
    //     response = model.chat(system, messages, subTools)
    //     if !has_tool_use(response): break
    //     for each tool_use: dispatch, append tool_result
    //   return last assistant text
}
```

### `TodoTracker` (new)

```java
public final class TodoTracker {
    public void update(List<TodoItem> todos);
    public List<TodoItem> get();
    public int roundsSinceTodo;
    public static class TodoItem {
        String content; String status;  // pending | in_progress | completed
    }
}
```

### `AgentLoop.executeRequests` (updated)

```java
private List<ToolExecutionResultMessage> executeRequests(List<ToolExecutionRequest> requests) {
    if (requests == null || requests.isEmpty()) return List.of();
    List<ToolExecutionResultMessage> results = new ArrayList<>();
    boolean poolChanged = false;
    boolean compactedNow = false;
    for (ToolExecutionRequest req : requests) {
        System.out.println(YELLOW + "> " + req.name() + RESET);
        Map<String, Object> args = parseArguments(req.arguments());

        // s20: 'compact' short-circuits the rest of the batch
        if ("compact".equals(req.name())) {
            history.clear();
            history.addAll(Compactor.compactHistory(history, model));  // wait, need to look at original code
            // ...
            compactedNow = true;
            break;
        }

        String output;
        if (BackgroundTasks.shouldRunBackground(req.name(), args)) {
            output = dispatchBackground(req, args);
        } else {
            output = dispatchSync(req, args);
        }

        if ("connect_mcp".equals(req.name())) poolChanged = true;
        if ("todo_write".equals(req.name())) todoTracker.roundsSinceTodo = 0;
        // else roundsSinceTodo++

        results.add(ToolExecutionResultMessage.from(req, output));
    }
    if (poolChanged) assembleHook.run();
    if (compactedNow) {
        history.add(UserMessage.from("[Compacted. Continue with summarized context.]"));
    }
    return results;
}
```

(Re-clarification: the `compact` tool handler does the actual
`compactHistory(history, summarizer)` and returns the summary text;
the loop just adds the `[Compacted. Continue...]` user message.
Other tool_use blocks in the same batch are dropped — the model
expects the next turn to be a fresh start.)

## Test plan (TDD)

Test files for s20 (RED → GREEN):

| File | Tests | Covers |
|---|---|---|
| `EditFileToolTest` | 3 | edit_file: success, text not found, error path |
| `GlobToolTest` | 3 | glob: matches, no matches, escape failure |
| `CompactToolTest` | 2 | compact: returns summary, completes normally |
| `TodoWriteToolTest` | 3 | todo_write: replace list, reset rounds-since, validation error |
| `LoadSkillToolTest` | 3 | load_skill: success, not found, list catalog |
| `SubAgentTest` | 2 | spawn subagent: returns text, handles tool_use loop |
| `RecoveryStateTest` | 2 | constructor, default fields |
| `WithRetryTest` | 4 | success first try, 429 retries with backoff, 529 swaps model after 2 consecutive, propagates other errors |
| `IsPromptTooLongErrorTest` | 4 | matches "prompt is too long", "context_length_exceeded", "max_context_window", doesn't match generic error |
| `MicroCompactTest` | 2 | replaces old tool results, keeps recent 3 |
| `SnipCompactTest` | 2 | no-op under max, drops middle range |
| `ToolResultBudgetTest` | 2 | no-op under budget, persists large |
| `AgentLoopMaxTokensTest` | 3 | first call max_tokens=8000, escalates to 16000 on stop_reason, sends continuation after 2 escalations |
| `AgentLoopTodoNudgeTest` | 2 | nudge fires after 3 rounds, no nudge after todo_write |
| `AgentLoopCompactTest` | 2 | compact tool short-circuits batch, calls compactHistory |

Total: **~37 new tests**, all RED before any production code.

## Lifecycle diagram (s20 agent_loop)

```
Lead REPL turn:
  history += user message
  agentLock.lock()
  AgentLoop.run(history):
    state = new RecoveryState(PRIMARY_MODEL)
    roundsSinceTodo = 0  // reset per turn
    while (true):
      // 1. Inject external work
      drainScheduledJobs(history)
      injectBackgroundNotifications(history)

      // 2. Context preparation (cheap → expensive)
      Compactor.toolResultBudget(history)
      Compactor.snipCompact(history)
      Compactor.microCompact(history)
      if Compactor.estimateSize(history) > CONTEXT_LIMIT:
        history = Compactor.compactHistory(history, model)

      // 3. Todo nudge
      if roundsSinceTodo >= 3:
        history += user("<reminder>Update your todos.</reminder>")
        roundsSinceTodo = 0

      // 4. Model call with retry + escalation
      try {
        response = Recovery.withRetry(
          () -> callOnce(buildRequest(history), state.currentModel),
          state)
      } catch (Exception e):
        if isPromptTooLongError(e) and !state.hasAttemptedReactiveCompact:
          history = Compactor.reactiveCompact(history, model)
          state.hasAttemptedReactiveCompact = true
          continue
        return errMsg

      if response.stopReason == MAX_TOKENS:
        if !state.hasEscalated:
          state.hasEscalated = true
          maxTokens = 16000
          continue
        if state.recoveryCount < 2:
          history += user(CONTINUATION_PROMPT)
          state.recoveryCount++
          continue
        return truncated

      maxTokens = 8000  // reset
      state.hasEscalated = false
      history += assistant(response)
      if !response.hasToolUse: return

      // 5. Tool dispatch
      for tool_use in response.content:
        if tool_use.name == "compact":
          history = Compactor.compactHistory(history, model)
          history += user("[Compacted. Continue with summarized context.]")
          break  // skip rest of batch
        if tool_use.name == "todo_write":
          output = todoTracker.update(parsed_todos)
          roundsSinceTodo = 0
        else:
          output = dispatchSync(tool_use, args)
          if tool_use.name == "connect_mcp": assembleHook.run()
          roundsSinceTodo++

        history += tool_result(tool_use_id, output)
  agentLock.unlock()
```

## Edge cases

1. **Compact called in middle of batch.** Drop subsequent
   tool_use blocks; the next turn starts with the trimmed history.
2. **Compact called when history is already short.** `compactHistory`
   still writes a transcript, then summarizes the (short) history.
   The summary is shorter but not necessarily shorter than the
   original — but the next call will succeed.
3. **529 twice in a row.** `with_retry` increments
   `state.consecutive529`; on the second consecutive 529, swap to
   `FALLBACK_MODEL_ID` if set. The `currentModel` field on the
   state is used for subsequent `callOnce` calls.
4. **429 three times in a row.** Exhausted retries; throw the
   exception. `callOnce` catches it and returns an error message.
5. **Prompt too long.** On the FIRST occurrence, run
   `reactiveCompact` and retry. On the second occurrence, give up
   and return an error message (we don't want infinite loop).
6. **Todo nudge after the very first turn.** `roundsSinceTodo` is
   reset to 0 at turn start. So 3 dispatches need to happen before
   the first nudge. If the model calls `todo_write` on dispatch 1,
   counter stays 0; nudge at dispatch 4.
7. **Todo_write validation error.** The handler returns
   `"Error: todos[0] has invalid status 'X'"` and does NOT reset
   `roundsSinceTodo`. The model can correct on the next turn.
8. **Subagent never finishes a tool_use loop.** Hard cap at 30
   iterations; return the last assistant text or `"Subagent
   finished without a text summary."`
9. **Skills directory doesn't exist.** `SkillRegistry` returns
   `"(no skills found)"` from `listSkills()`. `loadSkill` returns
   an error message.
10. **load_skill with no `<name>` argument.** Returns
    `"Error: name is required"` (validation).
11. **MCP tools discovered mid-turn.** Same as s19: the
    `connect_mcp` handler triggers `assembleHook.run()`, which
    rebuilds the pool. s20 doesn't change this.
12. **Background tasks fire during compact.** `injectBackgroundNotifications`
    runs at the top of each loop iteration, AFTER `drainScheduledJobs`.
    If a background completes while we're compacting, the
    notification will land in the next turn.

## What this plan does NOT change

- **Threading model**: same as s19. Lead under `agentLock`,
  teammates in their own threads, cron in its own thread, queue
  processor uses `tryLock`.
- **System prompt sections**: same as s19, plus "Skills catalog" and
  "Current time" (s20's additions are well-known and don't change
  the existing template).
- **MCP**: same as s19. `connect_mcp` is the 1 Lead tool from s19.
  No new MCP tools.
- **Worktree validation**: same regex `^[A-Za-z0-9._-]{1,64}$`.
- **Cron expression parser**: same as s14. `validate_cron` accepts
  5 fields, `cron_matches` handles `*`/`*/N`/`a,b`/`a-b`/digit.
- **Protocol routing**: same as s16. `matchResponse` is keyed on
  `request_id`.

## Build / verify plan

1. `mvn -B -o test-compile` — confirm RED state (lots of
   "找不到符号" errors).
2. Implement all the s20 changes.
3. `mvn -B -o test` — confirm GREEN. Expect 2215 (s19) + ~37 (s20
   new) = **2252** tests passing.
4. `mvn -q exec:java` smoke check (banner + prompt) with
   `ANTHROPIC_API_KEY=invalid` to confirm the prompt at least
   reads. (Real model calls require a real key.)
5. `git add ...` and commit in 3 parts: docs(plan) → feat(s20) →
   docs(README).

## Risk register

| Risk | Likelihood | Mitigation |
|---|---|---|
| `with_retry`'s exponential backoff doesn't actually fire (test mock doesn't sleep) | low | Tests can verify counter values, not actual elapsed time |
| `reactiveCompact` on the second occurrence creates an infinite loop | low | `hasAttemptedReactiveCompact` is the latch; second time we throw |
| `compactHistory`'s model call fails | low | Caller catches and falls back to `[Compacted]` placeholder |
| Langchain4j's `AnthropicStreamingChatModel` has a different exception type for 429/529 | medium | Tests on `isPromptTooLongError` are based on message text, not class name |
| `edit_file` and `glob` are also useful in teammates | low | Teammate sub-tool set is fixed at 8 in s18, unchanged in s20 |
| Subagent 30-iteration cap is too low | low | Same as Python teaching example |
