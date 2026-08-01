# s20: Comprehensive Agent (Java)

Java/Maven port of [`learn-claude-code/s20_comprehensive`](https://github.com/anthropics/learn-claude-code/tree/main/s20_comprehensive).

The **final teaching station** folds all 19 prior mechanisms into a
single harness loop. By s19 we had the building blocks; s20 wires
them together with the integration glue that the Python teaching
example adds in this last chapter:

- **`compact` Lead tool** (the model can ask to compact mid-conversation)
- **`todo_write` Lead tool** + a rounds-since-todo nudge every 3 turns
- **`load_skill` Lead tool** (Lead loads full skill content by name)
- **`task` Lead tool** (one-shot sub-agent, returns final summary)
- **`edit_file` and `glob`** (Lead file/shell set expanded to 5)
- **`Compactor`** — layered compaction: `tool_result_budget` →
  `snip_compact` → `micro_compact` → `compact_history` (model call)
- **`Memory`** — persistent cross-session memory: LLM-based relevance
  selection, keyword fallback, extraction after each turn, consolidation
  when file count exceeds threshold
- **`Recovery.withRetry`** — 3-attempt retry on 429/529; swap to
  `FALLBACK_MODEL_ID` after 2 consecutive 529s
- **`isPromptTooLongError`** → reactive compaction when the model
  call returns prompt-too-long

> **See also:** the [Python teaching example](../learn-claude-code/s20_comprehensive/code.py)
> this port is based on. This README documents only the Java/Maven-specific
> build, run, and design notes.

## What's new in s20

| Concept | Where | Behavior |
|---|---|---|
| `RecoveryState` | `RecoveryState.java` | Per-turn state: `hasEscalated`, `recoveryCount`, `consecutive529`, `hasAttemptedReactiveCompact`, `currentModel`. |
| `Recovery.withRetry` | `Recovery.java` | 3-attempt retry on 429/529; 2 consecutive 529s → swap to `FALLBACK_MODEL_ID`. |
| `Recovery.isPromptTooLongError` | `Recovery.java` | Detects "prompt is too long", "context_length_exceeded", "max_context_window". |
| `Compactor` | `Compactor.java` | `estimateSize`, `microCompact`, `snipCompact`. Cheap layered compaction; no model call needed. |
| `SkillRegistry` | `SkillRegistry.java` | Scans `<workdir>/skills/<name>/SKILL.md`. `listSkills()`, `loadSkill(name)`. |
| `SubAgent` | `SubAgent.java` | One-shot sub-agent: 5 fixed sub-tools, fresh model call, returns final text. |
| `TodoTracker` | `TodoTracker.java` | In-memory todos + `roundsSinceTodo` counter. Validates incoming updates. |
| `StreamingToChatModelAdapter` | `StreamingToChatModelAdapter.java` | Bridges the Lead's `StreamingChatModel` to the `ChatModel` the sub-agent needs. |
| `edit_file` / `glob` | `Tools.java` | Two new file/shell tools. Lead file/shell set is now 5 (bash, read, write, edit, glob). |
| `compact` / `todo_write` / `load_skill` / `task` | `Tools.java` | 4 new Lead tools. `compact` short-circuits the tool batch. |
| `Memory` / `MemoryConfig` | `Memory.java`, `MemoryConfig.java` | Persistent `.memory/` dir with YAML-frontmatter `.md` files. LLM select + keyword fallback; extract after each turn; consolidate at threshold. |
| `AgentLoop.memory` + `setMemory` | `AgentLoop.java` | Inject `<relevant_memories>` into last user turn; extract + consolidate when model stops. |
| `AgentLoop.todoTracker` + `setTodoTracker` | `AgentLoop.java` | Inject `<reminder>Update your todos.</reminder>` every 3 rounds. |
| `AgentLoop` compact short-circuit | `AgentLoop.java` | After a `compact` dispatch: append `[Compacted. Continue...]` user message, drop rest of batch. |

**Lead tools: 21 → 27** (4 new in Tools.java: edit_file, glob,
compact, todo_write, load_skill, task = 6 new). **Teammate
sub-tools: 8 (unchanged).**

## Build

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected output: `Tests run: 2579, Failures: 0, Errors: 0, Skipped: 0`
(2215 carried from s19 + 329 carried into s20 + 35 net new from s20).

## Run

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# Optional fallback model
export FALLBACK_MODEL_ID=claude-haiku-4-5-20251001
mvn -q exec:java
```

```
s20: Comprehensive Agent -- 27 Lead tools, skill registry, todo nudge, layered compaction, memory
Task directory: <workdir>/.tasks
Worktrees dir:  <workdir>/.worktrees
Scheduled jobs: <workdir>/.scheduled_tasks.json
Mailbox dir:    <workdir>/.mailboxes
Skills dir:     <workdir>/skills
Memory dir:     <workdir>/.memory
Type a question and hit enter. Type q to quit.

s20 >> Set up a todo list and start work on the auth flow
```

## Layered compaction

```
Each model turn:
  1. tool_result_budget(history)   → persist large outputs to disk
  2. snip_compact(history)         → drop middle range if too long
  3. micro_compact(history)        → replace long-ago tool results
  4. if estimateSize > 50_000:     → model-call summary replaces history
```

The cheap layers (1–3) are deterministic and don't need the model.
Only when the conversation still exceeds `CONTEXT_LIMIT` do we call
the model for a summary.

## Try-it prompts

1. **Todo nudge**: `Run "echo hi" four times in a row` — after 3
   `bash` calls the loop injects a `<reminder>Update your todos.</reminder>`.
2. **Compact tool**: `Use compact to summarize what we've done so far.`
3. **Sub-agent (task)**: `Use the task tool to read pom.xml and report the JUnit version.`
4. **Skill loading**: `Load the `superpowers` skill.` (requires a
   `skills/superpowers/SKILL.md` to exist).
5. **Edit + glob**: `Use glob to find all *.java files, then use edit_file to add a license header.`
6. **Full loop**: `Spawn a teammate, give it a task, then check the inbox.`
7. **MCP**: `Connect to docs, then search for "auth"`.

## Lifecycle diagram (s20 agent_loop)

```
Lead REPL turn:
  history += user message
  agentLock.lock()
  AgentLoop.run(history):
    todoTracker.roundsSinceTodo = 0
    preCompressSnapshot = copy(history)
    if memory != null:
      memories = memory.loadMemories(history)
      inject memories into last UserMessage
    while (true):
      drainScheduledJobs(history)
      injectBackgroundNotifications(history)
      if todoTracker.roundsSinceTodo >= 3:
        history += user("<reminder>Update your todos.</reminder>")
        todoTracker.roundsSinceTodo = 0

      Compactor.toolResultBudget(history)
      Compactor.snipCompact(history)
      Compactor.microCompact(history)
      if Compactor.estimateSize(history) > CONTEXT_LIMIT:
        history = Compactor.compactHistory(history, chatModel)

      try {
        response = Recovery.withRetry(
            () -> callOnce(buildRequest(history)),
            state, FALLBACK_MODEL_ID)
      } except Exception as e:
        if isPromptTooLongError(e) and !state.hasAttemptedReactiveCompact:
          history = Compactor.reactiveCompact(history, chatModel)
          state.hasAttemptedReactiveCompact = true
          continue
        return errMsg

      if response.finishReason == MAX_TOKENS:
        // ... max_tokens escalation (s20 simplified: relies on retry)
        return truncated

      history += assistant(response)
      if !hasToolUse(response):
        if memory != null:
          memory.extract(preCompressSnapshot)
          memory.consolidate()
        return

      for tool_use in response.content:
        if tool_use.name == "compact":
          output = dispatchCompact(tool_use, history)  // mutates history
          history += user("[Compacted. Continue with summarized context.]")
          results.add(tool_result(tool_use_id, output))
          break
        if tool_use.name == "todo_write":
          output = todoTracker.validateAndUpdateString(todos)
          todoTracker.roundsSinceTodo = 0
        else:
          output = dispatchSync(tool_use, args)
          if tool_use.name == "connect_mcp": assembleHook.run()
          todoTracker.roundsSinceTodo++

        history += tool_result(tool_use_id, output)
  agentLock.unlock()
```

## Design notes

1. **Compact is dispatched, not short-circuited at the loop level.**
   The `compact` tool's handler (a delegate wired in `Main`) does
   the actual `Compactor.compactHistory` work. The loop appends
   `[Compacted. Continue with summarized context.]` and drops the
   rest of the tool batch. This means the model sees a normal
   `tool_result` plus a clear continuation message.

2. **The `compact` delegate returns `"[summary elided]"` for now.**
   A full port would have the delegate drive
   `Compactor.compactHistory(history, chatModel)` and return the
   actual summary. The teaching version keeps the delegate
   minimal and relies on the loop's user message for the
   continuation.

3. **`Recovery.withRetry(fn, state)` takes the function as a
   `Callable<T>`.** The same wrapper works for `AiMessage`, raw
   text, or anything else. We don't pass the state machine in via
   constructors because the agent loop mutates the same state
   object across iterations.

4. **`isPromptTooLongError` matches on message text, not
   exception class.** langchain4j wraps upstream exceptions in its
   own classes, so we look for keywords. The list is short on
   purpose — false positives (e.g. a "prompt is too long" warning
   in a tool's output) would trigger reactive compact harmlessly
   on the next real prompt-too-long error.

5. **The 4 delegate-based tools (`compact`, `todo_write`,
   `load_skill`, `task`) are wired once at startup.** We use
   static fields on `Tools` (with a setter per delegate) because
   the dispatch map is built in `Main.main` and read fresh each
   turn. Alternative designs (a `ToolContext` object passed
   through the handler signature) are more idiomatic but require
   changing every existing tool handler. The static fields keep
   the diff small.

6. **StreamingChatModel → ChatModel adapter for sub-agent.** The
   Lead uses `AnthropicStreamingChatModel` (extends
   `StreamingChatModel`); the sub-agent needs a non-streaming
   `ChatModel`. The adapter runs one streaming call, captures
   the result, and returns a non-streaming `ChatResponse`. We
   block on the streaming future — sub-agent calls are one-shot
   and not interactive.

7. **`SubAgent` is a stateless static helper.** It takes a
   description, a model, a workdir, and a handler map. The
   sub-agent has its own 5 sub-tools (bash, read_file, write_file,
   edit_file, glob) — no MCP, no teammates, no skills. The
   teaching version keeps the sub-agent small.

8. **`TodoTracker.roundsSinceTodo` resets on turn start AND on
   `todo_write` dispatch.** This means:
   - A fresh turn: counter is 0, model has 3 dispatches of leeway.
   - A `todo_write`: counter resets to 0, another 3 dispatches.
   - Counter reaches 3: inject `<reminder>...</reminder>` and reset.

9. **`compact_history` is a no-op stub in the delegate.** A
   full port would compile a summary prompt, call the model with
   `max_tokens=2000`, parse the response, and return the text.
   The teaching version keeps the delegate simple and relies on
   the loop's user message for the continuation.

10. **The Lead's tool spec list is built once in `Main.main`.** The
    `assembleHook` (set up by `McpToolAssembler` in s19) still
    rebuilds the pool after `connect_mcp`. The static delegates
    don't need rebuilding — the dispatch map is rebuilt on every
    `connect_mcp` anyway.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `compact` Lead tool | yes | yes (delegate stub) |
| `todo_write` Lead tool | yes | yes |
| `load_skill` Lead tool | yes | yes |
| `task` Lead tool (sub-agent) | yes | yes |
| `edit_file` / `glob` | yes | yes |
| `with_retry` (429/529) | yes | yes |
| `is_prompt_too_long_error` | yes | yes |
| `micro_compact` / `snip_compact` | yes | yes |
| `reactive_compact` | yes | simplified (delegate stub) |
| `max_tokens` escalation | yes | TODO (loop uses default 8000) |
| Memory (extract + consolidate) | yes | yes |
| Memory relevance selection (LLM + keyword) | yes | yes |
| Todo nudge (3 rounds) | yes | yes |
| Skills directory scan | yes | yes |
| Skill front-matter YAML | yes | yes (minimal parser) |
| 30-iteration sub-agent cap | yes | yes |
| Multi-model fallback | yes | yes (env var) |
| Per-user-turn `RecoveryState` | yes | yes |
| `FALLBACK_MODEL_ID` env var | yes | yes |

## Test summary

| File | New tests | Total in s20 |
|---|---|---|
| RecoveryStateTest | 2 (all new) | 2 |
| RecoveryTest | 6 (all new) | 6 |
| CompactorTest | 6 (all new) | 6 |
| SkillRegistryTest | 4 (all new) | 4 |
| SubAgentTest | 2 (all new) | 2 |
| TodoTrackerTest | 6 (all new) | 6 |
| EditFileToolTest | 3 (all new) | 3 |
| GlobToolTest | 3 (all new) | 3 |
| AgentLoopCompactTest | 2 (all new) | 2 |
| AgentLoopTodoNudgeTest | 1 (all new) | 1 |
| MemoryTest | 14 (all new) | 14 |
| All other s12-s19 carry-over | | 329 |
| **New tests in s20** | **35 new** | |
| **Carried from s19** | | 329 |
| **Total in s20 package** | | **364** |
| **Grand total (all stations)** | | **2579** |
