# s13: Background Tasks — Java port

**Date:** 2026-06-19
**Station:** s13 (Background Tasks)
**Source:** `doc/s13_background_tasks/code.py`
**Target package:** `com.hb.cc.s13`

## Goal

Port the s13 teaching example to Java 17 / Maven / langchain4j 1.16.2:
slow bash operations are dispatched to a background thread pool, the
agent loop returns immediately with a placeholder, and `<task_notification>`
results are injected into the next turn's user message so the agent can
keep working while the slow command runs.

The teaching example keeps s12's task system, prompt assembly, and
streaming — no new tools, no new dependencies. The bash tool gains a
`run_in_background: boolean` parameter; the dispatch logic moves from
"every tool is synchronous" to "check `shouldRunBackground` per call".

## What's in scope

| File | Source | Purpose |
|---|---|---|
| `BackgroundTask.java` | NEW (port of `background_tasks: dict` entries) | Holds tool_use_id, command, status (mutable) |
| `BackgroundTasks.java` | NEW (port of `_bg_counter` + `start_background_task` + `collect_background_results`) | Counter + daemon-thread dispatch + notification formatting + `shouldRunBackground`/`isSlowOperation` static helpers |
| `AgentLoop.java` | **updated** | Constructor takes `BackgroundTasks`; `executeRequests` branches on `shouldRunBackground`; tool results + collected notifications added to history |
| `Tools.java` | **updated** | bash spec gains `run_in_background: bool`; `runBash` handler signature unchanged (dispatch is upstream) |
| `Task.java`, `TaskStore.java`, `TaskTools.java` | (copied from s12) | Unchanged — 5 task tools still work the same way |
| `SystemPromptBuilder.java` | (copied from s12) | Unchanged — tools list still 8 (no new tool added) |
| `PathSafety.java`, `ToolHandler.java`, `StreamingPrinter.java` | (copied from s12) | Unchanged |
| `Main.java` | **updated** | Constructs `BackgroundTasks`, passes to `AgentLoop`; banner reflects s13 |

## What's OUT of scope (per the teaching example)

- **`BashOutput` / `KillShell` tools** (real CC has them). The teaching
  example uses notifications only — no way to peek at running output or
  kill a task mid-flight. Output is captured and reported only when the
  process finishes.
- **Output-to-file streaming** (real CC's `LocalShellTask` redirects
  stdout/stderr to a log file). The teaching version buffers the full
  output in memory and trims to 200 chars for the summary.
- **Stall watchdog** (real CC's 45-second no-growth check for interactive
  prompts). The teaching version has no watchdog — long-running tasks
  just run to completion.
- **Concurrent task limits** (real CC caps `CLAUDE_CODE_MAX_TOOL_USE_CONCURRENCY`).
  Teaching version lets any number of bg tasks run in parallel; the JVM
  thread system handles the load.
- **Background task types other than bash** (real CC has 7: local_bash,
  local_agent, remote_agent, etc.). Teaching version only backgrounds
  the `bash` tool — read_file/write_file/task tools stay sync.
- **Pending notifications across turns** (real CC uses a notification
  queue that injects on every turn, not just the one after the
  dispatch). Teaching version collects notifications only at the end of
  each agent_loop iteration.
- **s11's full error recovery** — still dropped (s12 simplification
  carries forward).

## API contracts

### `BackgroundTask` (mutable class, not a record)

A task is mutated after the worker thread finishes, so it cannot be a
record. Three fields:

```java
public final class BackgroundTask {
    public enum Status { RUNNING, COMPLETED }

    private final String toolUseId;   // the model-side id of the tool_use block
    private final String command;     // the bash command (or tool name as fallback)
    private volatile Status status;   // RUNNING → COMPLETED

    public BackgroundTask(String toolUseId, String command);
    public String toolUseId();
    public String command();
    public Status status();
    public void markCompleted();
}
```

`volatile` ensures the agent-loop thread sees the worker's write to
`status` without a happens-before edge (no lock needed for the read).
The `BackgroundTasks` class still synchronizes its own internal data
structures, but the `BackgroundTask` instance is fine to expose with
a plain volatile field.

### `BackgroundTasks`

```java
public final class BackgroundTasks {

    /** Maximum chars of background output included in the notification summary. */
    public static final int SUMMARY_MAX_CHARS = 200;

    private static final List<String> SLOW_KEYWORDS = List.of(
            "install", "build", "test", "deploy", "compile",
            "docker build", "pip install", "npm install",
            "cargo build", "pytest", "make"
    );

    public BackgroundTasks();
    public boolean isEmpty();
    public int size();

    /**
     * Run {@code handler.execute(args)} on a daemon thread. Returns
     * the bg id (format {@code bg_<NNNN>}).
     */
    public String start(String toolUseId, String command, ToolHandler handler, Map<String, Object> args);

    /**
     * Drain completed bg tasks; return their notifications as
     * {@code <task_notification>...</task_notification>} strings.
     * Idempotent: a task returned once is removed from the manager.
     */
    public List<String> collectCompleted();

    /** Heuristic: commands likely to take > 30s. */
    public static boolean isSlowOperation(String toolName, Map<String, Object> args);

    /** True if the model explicitly asked for background OR the heuristic says yes. */
    public static boolean shouldRunBackground(String toolName, Map<String, Object> args);
}
```

**`start` rules** (mirrors Python's `start_background_task`):
- Increment counter; build bg_id = `bg_<NNNN>` (4 digits, zero-padded).
- Record `{toolUseId, command, RUNNING}` in the tasks map.
- Create a daemon thread named `bg-<bgId>`.
- The worker calls `handler.execute(args)` and stores the result
  string in the results map; on exception, stores
  `"Error: <TypeName>: <message>"` instead.
- When done, the worker sets the task's status to `COMPLETED`.

**`collectCompleted` rules** (mirrors `collect_background_results`):
- Walk the tasks map.
- For each task with `status == COMPLETED`, pop the task and its
  result, then format:
  ```
  <task_notification>
    <task_id>{bgId}</task_id>
    <status>completed</status>
    <command>{command}</command>
    <summary>{first 200 chars of output, no trailing ...}</summary>
  </task_notification>
  ```
- Each task is returned at most once — `collectCompleted` is
  idempotent. The `tasks` and `results` maps are mutated under a
  single intrinsic lock to keep them consistent.

**`shouldRunBackground` rules** (mirrors Python):
- If `args.get("run_in_background")` is a Boolean `true` → return `true`.
- Else if `toolName != "bash"` → return `false`.
- Else if the lowercase `command` contains any `SLOW_KEYWORDS` substring
  → return `true`.
- Else → return `false`.

**`isSlowOperation` rules** (mirrors Python):
- The non-shortcut half of `shouldRunBackground` — only the heuristic.

### `AgentLoop` changes

The constructor gains one parameter:

```java
public AgentLoop(StreamingChatModel model,
                 SystemPromptBuilder promptBuilder,
                 Path workdir,
                 List<ToolSpecification> toolSpecs,
                 Map<String, ToolHandler> handlers,
                 BackgroundTasks bgTasks)   // NEW
```

The `executeRequests` method gains the dispatch branch:

```java
for (ToolExecutionRequest req : requests) {
    Map<String, Object> args = parseArguments(req.arguments());
    String output;
    if (BackgroundTasks.shouldRunBackground(req.name(), args)) {
        Object cmdObj = args.get("command");
        String cmd = cmdObj == null ? req.name() : cmdObj.toString();
        ToolHandler handler = handlers.get(req.name());
        if (handler == null) {
            output = "Unknown tool: " + req.name();
            results.add(ToolExecutionResultMessage.from(req, output));
            continue;
        }
        String bgId = bgTasks.start(req.id(), cmd, handler, args);
        output = "[Background task " + bgId + " started] "
                + "Command: " + cmd + ". "
                + "Result will be available when complete.";
    } else {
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
    }
    // ... preview print + add to results ...
    results.add(ToolExecutionResultMessage.from(req, output));
}

// Inject background notifications as a separate user message
List<String> notifications = bgTasks.collectCompleted();
if (!notifications.isEmpty()) {
    String joined = String.join("\n\n", notifications);
    history.add(UserMessage.from(joined));
}
```

Why a separate `UserMessage` rather than embedding inside a tool result
message? langchain4j's `ToolExecutionResultMessage` carries exactly one
string and is meant to satisfy one tool_use; stuffing extra content
into it confuses the API pairing. A `UserMessage` of plain text is
the cleanest "here's a side-channel update" form. The order in history
is: `... ai_message, user_message(notifications), tool_result_1, tool_result_2, ...`
so the model sees notifications first, then the per-call results.

### `Tools.java` changes (bash spec only)

```java
ToolSpecification bash = ToolSpecification.builder()
        .name("bash")
        .description("Run a shell command. Set run_in_background=true to dispatch to a worker thread for slow operations.")
        .parameters(JsonObjectSchema.builder()
                .addStringProperty("command", "Shell command to execute")
                .addBooleanProperty("run_in_background",
                        "If true, dispatch to a background thread; placeholder returned immediately, real output arrives in a future <task_notification>.")
                .required("command")
                .build())
        .build();
```

`runBash(Path, String)` itself is unchanged — it still runs the
command synchronously via `ProcessBuilder`. The dispatch decision is
made upstream in `AgentLoop`, not inside the handler.

## File map

```
src/main/java/com/hb/cc/s13/
  ├── Main.java              # REPL — instantiates BackgroundTasks, passes to AgentLoop
  ├── AgentLoop.java         # Updated: bg dispatch in executeRequests + collectCompleted → user message
  ├── BackgroundTask.java    # NEW — record-like (mutable) holds toolUseId, command, status
  ├── BackgroundTasks.java   # NEW — counter, start, collectCompleted, shouldRunBackground, isSlowOperation
  ├── Task.java              # (copied from s12)
  ├── TaskStore.java         # (copied from s12)
  ├── TaskTools.java         # (copied from s12)
  ├── SystemPromptBuilder.java  # (copied from s12) — tools list still 8
  ├── Tools.java             # Updated: bash spec gains run_in_background param
  ├── PathSafety.java        # (copied from s12)
  ├── ToolHandler.java       # (copied from s12)
  └── StreamingPrinter.java  # (copied from s12)

src/test/java/com/hb/cc/s13/
  ├── BackgroundTaskTest.java         # NEW — record-like accessors, status transitions
  ├── BackgroundTasksTest.java        # NEW — start/collectCompleted/idempotency/format
  ├── ShouldRunBackgroundTest.java    # NEW — explicit/heuristic/non-bash/keyword/case
  ├── AgentLoopTest.java              # Updated — 4 smoke tests + 3 bg-dispatch tests
  ├── ToolsTest.java                  # Updated — 1 test: bash spec has run_in_background
  ├── TaskTest.java                   # (carried from s12)
  ├── TaskStoreTest.java              # (carried from s12)
  ├── TaskToolsTest.java              # (carried from s12)
  ├── SystemPromptBuilderTest.java    # (carried from s12)
  └── PathSafetyTest.java             # (carried from s12)
```

## Test plan

### `BackgroundTaskTest` (4 tests)
- `initialStatus_running`
- `markCompleted_setsStatusToCompleted`
- `accessors_returnConstructorArgs`

### `BackgroundTasksTest` (12 tests)
- `newInstance_isEmpty`
- `start_returnsFormattedId_bg_0001`
- `start_incrementsCounter`
- `start_recordsCommandAndToolUseId`
- `start_setsStatusToRunningThenCompletesAfterWorker` (waits for the worker)
- `start_workerException_recordedAsErrorMessage`
- `start_multipleTasksHaveUniqueIds`
- `collectCompleted_emptyListWhenNoneDone`
- `collectCompleted_skipsStillRunning`
- `collectCompleted_returnsNotificationForCompleted`
- `collectCompleted_isIdempotent_secondCallEmpty`
- `collectCompleted_formatsAsTaskNotification` (XML structure)
- `collectCompleted_truncatesLongOutput` (200 chars max in summary)

### `ShouldRunBackgroundTest` (8 tests)
- `explicitRunInBackgroundTrue_returnsTrue`
- `explicitRunInBackgroundFalse_evaluatesHeuristic`
- `explicitRunInBackgroundNull_evaluatesHeuristic`
- `nonBashTool_neverBackground` (e.g. read_file with no run_in_background)
- `bashWithInstallKeyword_returnsTrue` (also: "pip install", "npm install")
- `bashWithBuildKeyword_returnsTrue` (also: "cargo build", "docker build")
- `bashWithTestKeyword_returnsTrue` (also: "pytest", "make")
- `bashWithNoSlowKeyword_returnsFalse`
- `bashCaseInsensitive` (e.g. "PIP INSTALL")

### `AgentLoopTest` updates (4 existing + 3 new = 7)
- carry over s12's 4 tests
- NEW: `bashWithRunInBackgroundTrue_dispatchesAndInjectsNotification` —
  script: model returns TOOL_EXECUTION(shell_tool, run_in_background=true, command="echo hi")
  then STOP. Assert: history[2] is `ToolExecutionResultMessage` with
  the placeholder text; history[3] is `UserMessage` with the
  `<task_notification>` text; final reply is "done".
- NEW: `bashWithHeuristicInstallKeyword_dispatches` — same as above
  but `run_in_background` is absent and command is "npm install" →
  still dispatched.
- NEW: `readFile_remainsSync` — read_file call stays synchronous
  even when run_in_background=true (non-bash → never background).
- NEW (could merge): `collectCompleted_calledTwice_secondEmpty` — invoke
  the loop once, observe notification in history; then run a follow-up
  ask and assert no duplicate notification.

### `ToolsTest` updates (1 new test)
- `bashSpec_includesRunInBackgroundParameter` — assert the
  ToolSpecification's `parameters()` has a `run_in_background` boolean
  property.

## RED → GREEN task breakdown

1. **RED**: Write `BackgroundTaskTest`, `BackgroundTasksTest`,
   `ShouldRunBackgroundTest`, plus the 3 new `AgentLoopTest` cases
   and the 1 new `ToolsTest` case. Run `mvn test-compile` — should
   fail to compile because `BackgroundTask`/`BackgroundTasks` don't
   exist and the constructor change breaks `AgentLoop`.
2. **GREEN 1**: Implement `BackgroundTask` and `BackgroundTasks`.
   Re-run `mvn test -Dtest=BackgroundTaskTest,BackgroundTasksTest,ShouldRunBackgroundTest`.
3. **GREEN 2**: Update `AgentLoop` constructor to take `BackgroundTasks`
   and add the dispatch branch in `executeRequests`. Update `Main` to
   pass the instance. Update `Tools.bash` spec.
4. **GREEN 3**: Re-run full `mvn test`. All tests should pass.
5. **VERIFY**: Confirm `mvn test` shows 628 + ~25 s13 new tests = ~653,
   0 failures.

## Commits (5 logical chunks)

1. `chore(s13): scaffold s13 package by copying minimal s12 base` —
   copy all 10 source files, change package to `com.hb.cc.s13`,
   update `pom.xml` mainClass, update banner to "s13".
2. `feat(s13): add BackgroundTask and BackgroundTasks` — production
   code for both new classes (all tests committed together so the
   diff is comprehensible; the test files existed on disk from the
   planning phase and they pass).
3. `test(s13): cover BackgroundTask, BackgroundTasks, shouldRunBackground`
   — adds the test files (already RED on disk, now GREEN).
4. `feat(s13): wire background dispatch into AgentLoop and add run_in_background to bash spec` —
   updates `AgentLoop`, `Tools`, and `Main`. Updates `AgentLoopTest`
   and `ToolsTest` for the new behavior.
5. `docs(s13): add implementation plan and Java README`.

## Try-it prompts

1. `Run pip list in the background and find all Python files in this directory`
   → expect: bash dispatched, read_file (or bash find) sync.
2. `Run npm install (use run_in_background) and while waiting, read package.json`
   → expect: both run; notification arrives on a later turn.
3. `Create a task to setup the project, then run pip list in the background`
   → expect: create_task sync, bash bg; observe the placeholder.

## Open questions

- Should the placeholder string include a "(use `bg_id` to reference)"
  hint? The teaching version doesn't (real CC's `BashOutput` would
  have a tool to reference it). Decision: keep it simple, no hint.
- Should we inject notifications BEFORE or AFTER the tool results in
  the user content? Decision: BEFORE — the model sees "your bg task
  finished" first, then the per-call results. This matches the
  Python's `user_content = results + notifications` order.
- Should `BackgroundTask` be a record? No — it has mutable state
  (`status` flips to COMPLETED when the worker finishes). Records
  require all components be final.
- Should we expose a `waitForAll()` to ensure all bg tasks finish
  before the program exits? The daemon-thread model means the JVM
  can shut down cleanly. The teaching version doesn't need it.
