# s13: Background Tasks — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`.
s13 focuses on **background dispatch**: slow bash operations are
sent to daemon threads so the agent can keep working while they
run, and finished results arrive as `<task_notification>` text in
the next user message.

The teaching example keeps s12's 8 tools (3 file/shell + 5 task).
No new tools, no new dependencies — the bash tool gains a single
new parameter (`run_in_background`) and the agent loop's dispatch
logic gains a single new branch.

Package: `com.hb.cc.s13`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s13.Main
src/main/java/com/hb/cc/s13/
  ├── Main.java              # REPL — instantiates BackgroundTasks
  ├── AgentLoop.java         # Updated: 6-arg ctor; shouldRunBackground branch
  ├── BackgroundTask.java    # NEW — {toolUseId, command, status} with volatile status
  ├── BackgroundTasks.java   # NEW — counter, start, collectCompleted, shouldRunBackground
  ├── Task.java              # (carried from s12)
  ├── TaskStore.java         # (carried from s12)
  ├── TaskTools.java         # (carried from s12) — 5 task tools unchanged
  ├── SystemPromptBuilder.java  # (carried from s12) — tools list still 8
  ├── Tools.java             # Updated: bash spec gains run_in_background: bool
  ├── PathSafety.java        # (carried from s12)
  ├── ToolHandler.java       # (carried from s12)
  └── StreamingPrinter.java  # (carried from s12)
src/test/java/com/hb/cc/s13/
  ├── BackgroundTaskTest.java         # 4 tests — record-like state machine
  ├── BackgroundTasksTest.java        # 14 tests — start/collect/idempotency/format
  ├── ShouldRunBackgroundTest.java    # 14 tests — explicit/heuristic/non-bash
  ├── AgentLoopTest.java              # 9 tests — 4 carried + 5 background-dispatch
  ├── ToolsTest.java                  # 11 tests — 10 carried + bash spec
  ├── TaskTest.java                   # 8 (carried)
  ├── TaskStoreTest.java              # 19 (carried)
  ├── TaskToolsTest.java              # 13 (carried)
  ├── SystemPromptBuilderTest.java    # 10 (carried)
  └── PathSafetyTest.java             # 4 (carried)
docs/superpowers/plans/2026-06-19-s13-background-tasks.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s13.*`) |
|---|---|
| `@dataclass Task` | `Task` (carried from s12) |
| `_bg_counter: int` | `BackgroundTasks.counter` (AtomicInteger) |
| `background_tasks: dict[str, dict]` | `BackgroundTasks.tasks` (LinkedHashMap, synchronized) |
| `background_results: dict[str, str]` | `BackgroundTasks.results` (LinkedHashMap, synchronized) |
| `background_lock: Lock` | `synchronized (this)` on `BackgroundTasks` |
| `is_slow_operation(tool_name, tool_input)` | `BackgroundTasks.isSlowOperation(name, args)` |
| `should_run_background(tool_name, tool_input)` | `BackgroundTasks.shouldRunBackground(name, args)` |
| `start_background_task(block) -> str` | `BackgroundTasks.start(toolUseId, command, handler, args)` |
| `collect_background_results() -> list[str]` | `BackgroundTasks.collectCompleted()` |
| `run_bash(command, run_in_background)` | `Tools.runBash` (unchanged — dispatch is upstream) |
| `<task_notification>` format | `BackgroundTasks.formatNotification` |
| Agent loop dispatch + injection | `AgentLoop.run` — `shouldRunBackground` branch in `executeRequests` + `injectBackgroundNotifications` |

---

## The 8 tools (unchanged from s12)

| Tool | Description |
|---|---|
| `bash` | **Updated**: now accepts `run_in_background: bool` to dispatch slow commands. |
| `read_file` | Read file contents (with optional line limit). |
| `write_file` | Write content to a file. |
| `create_task` / `list_tasks` / `get_task` / `claim_task` / `complete_task` | The 5 task tools (unchanged from s12). |

The bash tool's handler signature is unchanged — `runBash(Path, String)`
runs synchronously via `ProcessBuilder`. The dispatch decision lives
upstream in `AgentLoop.executeRequests`, which calls
`BackgroundTasks.shouldRunBackground(req.name(), args)` and either
calls the handler directly or hands it to `BackgroundTasks.start`.

---

## The dispatch policy: explicit request, heuristic fallback

```java
public static boolean shouldRunBackground(String toolName, Map<String, Object> args) {
    // Only bash honors the explicit flag — non-bash tools never background.
    if ("bash".equals(toolName) && args != null) {
        Object explicit = args.get("run_in_background");
        if (explicit instanceof Boolean b) {
            return b;
        }
    }
    return isSlowOperation(toolName, args);
}

public static boolean isSlowOperation(String toolName, Map<String, Object> args) {
    if (!"bash".equals(toolName)) return false;
    Object cmd = args == null ? null : args.get("command");
    if (!(cmd instanceof String s) || s.isEmpty()) return false;
    String lower = s.toLowerCase();
    for (String kw : SLOW_KEYWORDS) {        // install, build, test, deploy, ...
        if (lower.contains(kw)) return true;
    }
    return false;
}
```

The slow-keyword list mirrors the Python's:
`install, build, test, deploy, compile, docker build, pip install,
npm install, cargo build, pytest, make`.

The explicit flag is gated on `toolName == "bash"` — if the model
hallucinates `run_in_background: true` on a non-bash tool, the
heuristic correctly returns false (non-bash tools are never
slow enough to warrant backgrounding).

---

## BackgroundTasks lifecycle

### start

```java
String bgId = bgTasks.start(toolUseId, command, handler, args);
```

1. Increment `counter`, build `bgId = "bg_<NNNN>"` (4-digit zero-padded).
2. Insert `{toolUseId, command, RUNNING}` into `tasks` under `synchronized`.
3. Create a daemon thread named `bg-<bgId>` and `start()` it.
4. Return the `bgId` immediately.

The worker thread:
1. Calls `handler.execute(args)`.
2. Stores the result in `results` under `synchronized`.
3. Calls `task.markCompleted()` (flips the volatile `status` flag).

Worker exceptions are caught and stored as
`"Error: <TypeName>: <message>"` so the agent always gets a
string back, never a lost task.

### collectCompleted

```java
List<String> notifications = bgTasks.collectCompleted();
```

1. Under `synchronized`, walk the tasks map.
2. For each task with `status == COMPLETED`:
   - Pop the task + its result.
   - Format as:
     ```
     <task_notification>
       <task_id>bg_0001</task_id>
       <status>completed</status>
       <command>npm install</command>
       <summary>added 42 packages in 3s</summary>
     </task_notification>
     ```
   - Summary is the first 200 chars of the output (truncation, no `...` suffix).
3. Return the list.

`collectCompleted` is idempotent — each task is returned at most once.

---

## AgentLoop integration

The constructor gains a sixth parameter:

```java
public AgentLoop(StreamingChatModel model,
                 SystemPromptBuilder promptBuilder,
                 Path workdir,
                 List<ToolSpecification> toolSpecs,
                 Map<String, ToolHandler> handlers,
                 BackgroundTasks bgTasks)
```

The run loop injects notifications at the **start** of each iteration:

```java
public AiMessage run(List<ChatMessage> history) {
    while (true) {
        // Inject completed bg tasks BEFORE the next model call
        injectBackgroundNotifications(history);

        ChatRequest request = buildRequest(history);
        ChatResponse response = callOnce(request);
        // ...

        if (finish != FinishReason.TOOL_EXECUTION) {
            return aiMessage;
        }

        List<ToolExecutionResultMessage> results = executeRequests(...);
        history.addAll(results);
    }
}
```

Why **start** of the iteration, not end? Consider the last turn where
the model returns STOP without any new tool calls. If the inject were
at end-of-iter, it would never fire on that final turn and the
notification would be lost. By injecting at the start, the notification
is included in the next model request — even if that request is the
last one (the model still sees the notification before deciding to
return STOP).

The `executeRequests` method branches per call:

```java
if (BackgroundTasks.shouldRunBackground(req.name(), args)) {
    output = dispatchBackground(req, args);
    // → "[Background task bg_0001 started] Command: ... Result will be ..."
} else {
    output = dispatchSync(req, args);
}
```

---

## State machine

```
                ┌─────────── explicit run_in_background=true OR slow keyword
                │
   bash call ───┤
                │   yes   →  dispatch to daemon thread  →  placeholder now,
                │                                       →  <task_notification> later
                │
                │   no    →  run synchronously          →  result now
                ▼
        tool_result message
```

For a bash call, the user-visible flow is:
1. Model emits `tool_use(bash, command="npm install", run_in_background=true)`.
2. AgentLoop sees `shouldRunBackground` → true. Calls `BackgroundTasks.start` → returns `bg_0001`.
3. AgentLoop adds `tool_result: "[Background task bg_0001 started] ..."`.
4. AgentLoop makes another model call. Model sees the placeholder, may do other work.
5. Worker finishes. Result is in `BackgroundTasks.results`, status flips to COMPLETED.
6. Next iteration of the agent loop: `injectBackgroundNotifications` adds a `UserMessage` with the formatted `<task_notification>`.
7. Model sees the notification in the next request.

For non-bash tools (or `bash` with a fast command), the synchronous
path runs the handler inline and the result is included in the same
turn.

---

## What's preserved from s12

- 8 tools: 3 file/shell + 5 task. No new tools.
- Streaming chat pipeline (`StreamingPrinter` + `SystemPromptBuilder`).
- Section-based prompt assembly (4 sections: identity, tools, workspace, memory).
- Cache-on-unchanged-context pattern for system prompt.
- `PathSafety` rejects paths escaping the workdir.
- `TaskStore` (file-persisted task graph) and `TaskTools` (5 handlers).
- `AgentLoop.run` is still a basic streaming + tool-dispatch loop (no
  s11 recovery paths).

## What's new in s13

- **`BackgroundTask`** — Java class (not a record, since `status` is
  mutable) holding `{toolUseId, command, status}`. Status is `volatile`
  for cross-thread visibility.
- **`BackgroundTasks`** — counter (AtomicInteger), synchronized
  `tasks` + `results` maps, `start` (daemon-thread dispatch),
  `collectCompleted` (idempotent, XML-formatted notifications),
  `shouldRunBackground` and `isSlowOperation` static helpers.
- **`AgentLoop`** — 6-arg constructor. The dispatch branch in
  `executeRequests`. Notifications injected at the start of each
  iteration as `UserMessage.from(notificationText)`.
- **`Tools.bash` spec** — gains `run_in_background: bool` (default false).
  Handler signature unchanged.

## What's dropped (per the teaching example)

- **BashOutput / KillShell tools** (real CC has them). The teaching
  version uses notifications only — no way to peek at running output
  or kill a task mid-flight.
- **Output-to-file streaming** (real CC's `LocalShellTask` redirects
  stdout/stderr to a log file). The teaching version buffers full
  output in memory and trims to 200 chars for the summary.
- **Stall watchdog** (real CC's 45-second no-growth check for
  interactive prompts). The teaching version has no watchdog.
- **Concurrent task limits** (real CC caps
  `CLAUDE_CODE_MAX_TOOL_USE_CONCURRENCY`). Teaching version lets any
  number of bg tasks run in parallel.
- **Pending notifications across turns** (real CC uses a notification
  queue that injects on every turn, not just the one after dispatch).
  Teaching version collects notifications only at the start of each
  agent_loop iteration.
- **Background task types other than bash** (real CC has 7:
  local_bash, local_agent, remote_agent, etc.). Teaching version only
  backgrounds the `bash` tool.

This is a deliberate choice in the teaching material. In real CC, the
task layer and the error-recovery layer (and the background-task
layer) are independent and compose naturally. The teaching example
keeps the layers separate so the student focuses on one concern per
station.

If the s13 teaching code hits `max_tokens` or `prompt_too_long`, the
agent will likely return a short/truncated response — s11's recovery
paths are not present in s12 or s13. (The s13 simplification carries
s12's "no recovery" stance forward.)

---

## File format

Background task state is in-memory only (no files). Each task lives
in the `BackgroundTasks.tasks` map and is removed after
`collectCompleted` runs.

For comparison, the task system (s12) is still file-persisted:
tasks live in `<workdir>/.tasks/<id>.json` and are pretty-printed.
s13 adds background tasks as a separate in-memory layer.

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s13.Main)
```

You'll see the banner:
```
s13: Background Tasks — slow ops dispatched to daemon threads, results injected as <task_notification>
Task directory: /path/to/your/workdir/.tasks
```

## Try it

1. `Run pip list in the background and find all Python files in this directory`
   → The model should set `run_in_background: true` on the bash call. Watch for:
   - `[Background task bg_0001 started]` placeholder
   - A `<task_notification>` user message on the next turn

2. `Run npm install (use run_in_background) and while waiting, read package.json`
   → Both should run; the notification arrives after `read_file` completes.

3. `Create a task to setup the project, then run pip list in the background`
   → `create_task` runs sync, `bash` is dispatched. The placeholder
     tells the model the command is still running.

4. **Watch the colors**:
   - `> bash` (yellow) — tool invocation
   - `[Background task bg_0001 started] Command: npm install. Result will be available when complete.`
   - The injected notification appears as a separate user turn before the next model reply.

5. **Check the task directory** (still works from s12):
   ```sh
   ls -la .tasks/
   cat .tasks/task_<id>.json
   ```

---

## Design notes

- **Inject at the start of the iteration, not the end**: ensures
  notifications land even on the final turn where the model returns
  STOP. End-of-iter would miss notifications for the last turn.

- **Counter is `AtomicInteger`, not `int`**: avoids lock contention
  for the rare case of two threads calling `start` simultaneously.
  The actual task/result storage is still under `synchronized`.

- **`BackgroundTask.status` is `volatile`**: the worker thread writes
  it (in `markCompleted`); the agent-loop thread reads it (in
  `get(bgId).status()`). `volatile` gives a happens-before edge
  without needing a lock. The actual task/result map mutations are
  still synchronized for consistency.

- **`run_in_background` only on bash**: non-bash tools never
  background, even with the explicit flag. This is stricter than
  the Python (which would honor the flag regardless of tool name),
  but more robust against model hallucination of the parameter.

- **In-memory output, not file streaming**: matches the Python
  teaching version. Real CC's `LocalShellTask` streams to a log file
  via `ShellCommand.background(taskId)` so partial output is
  available; the teaching version captures the full output and
  exposes only the final 200 chars via the summary.

- **Daemon threads**: `Thread.setDaemon(true)` ensures the JVM can
  exit cleanly without waiting for in-flight background tasks. The
  teaching example doesn't need `waitForAll()` because the agent
  loop is event-driven; when the user closes the REPL, any
  in-flight threads die with the JVM.

- **Notifications are `UserMessage`s, not `ToolExecutionResultMessage`s**:
  `ToolExecutionResultMessage` is a 1:1 reply for one `tool_use`.
  Stuffing notifications into it would break the API's tool
  pairing semantics. A plain `UserMessage` with the notification
  text is the cleanest "side-channel update" form.

- **Order in history**: `[user, ai(tool), tool_result, user(notif),
  ai(done), ...]`. The notification arrives AFTER the tool result
  (the model always sees the placeholder first), matching the
  Python's `user_content = results + notifications` order.

- **Counter formatting `bg_<NNNN>` (4 digits, zero-padded)**:
  matches the Python's `f"bg_{_bg_counter:04d}"`. The teaching
  example doesn't bump past 9999, so 4 digits is plenty.

---

## Test summary

| Class | Tests | Notes |
|---|---|---|
| `BackgroundTaskTest` | 4 | state machine: initial status, markCompleted, accessors, enum |
| `BackgroundTasksTest` | 14 | counter, dispatch, worker exception, idempotent collect, XML format, summary truncation |
| `ShouldRunBackgroundTest` | 14 | explicit, heuristic, non-bash, slow keywords, case-insensitive, empty command |
| `AgentLoopTest` | 9 | 4 smoke + 5 dispatch (bg true, heuristic, read_file sync, sync echo, multi-bg idempotency) |
| `ToolsTest` | 11 | 10 carried + bash spec has `run_in_background` |
| `TaskTest` | 8 | (carried from s12) |
| `TaskStoreTest` | 19 | (carried from s12) |
| `TaskToolsTest` | 13 | (carried from s12) |
| `SystemPromptBuilderTest` | 10 | (carried from s12) |
| `PathSafetyTest` | 4 | (carried from s12) |
| **s13 total** | **106** | (52 new + 54 copies) |

Plus regression for s02..s12: 630 tests. **Grand total: 736 tests, 0 failures.**

The 5 new AgentLoopTest cases use `CountDownLatch` for timing — the
test runs `loop.run(history)` twice with a worker latch between
runs, ensuring deterministic notification arrival regardless of how
fast the worker completes. Without this, the test would be racy: if
the worker finishes before the second model call, the notification
might or might not be in the history depending on scheduler timing.
