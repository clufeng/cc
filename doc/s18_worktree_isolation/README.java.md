# s18: Worktree Isolation (Java)

Java/Maven port of [`learn-claude-code/s18_worktree_isolation`](https://github.com/anthropics/learn-claude-code/tree/main/s18_worktree_isolation).
Gives every task a private **git worktree** so concurrent
teammates don't overwrite each other's files.

> **See also:** the [Python teaching example](../learn-claude-code/s18_worktree_isolation/code.py)
> this port is based on. This README documents only the Java/Maven-specific
> build, run, and design notes.

## What's new in s18

| Concept | Where | Behavior |
|---|---|---|
| `WorktreeRegistry.create/remove/keep/list` | `WorktreeRegistry.java` | Wraps `git worktree add/remove` + `git branch -D` + an `events.jsonl` audit log. |
| `WorktreeRegistry.validateName` | `WorktreeRegistry.java` | Static regex check `[A-Za-z0-9._-]{1,64}`; rejects `..`/`.` and path-traversal names. |
| `Task.worktree` field | `Task.java` | New 7th record component; `null` = no binding. JSON output always carries the field. |
| `TaskStore.bindTaskToWorktree/clearWorktree` | `TaskStore.java` | Set/clear the worktree name; **never** changes task status (binding ≠ claiming). |
| `Tools.runBash/Read/Write` with `Path cwd` | `Tools.java` | New 4-arg overload; the 3-arg form delegates with `cwd = workdir`. |
| 3 new Lead tools | `WorktreeTools.java` | `create_worktree`, `remove_worktree`, `keep_worktree` → Lead goes 17 → 20 tools. |
| `TeammateRunner.wtCtx` | `TeammateRunner.java` | Per-instance `String[1]` cwd holder. `claim_task` sets it from `task.worktree`; `complete_task` clears it. |
| `WorktreeEvent` record | `WorktreeEvent.java` | `{type, worktree, taskId, ts}` line written to `<workdir>/.worktrees/events.jsonl`. |

**Lead tools: 17 → 20.**
**Teammate sub-tools: 8 (unchanged) — bash/read/write now cwd-aware.**

## Build

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected output: `Tests run: 1886, Failures: 0, Errors: 0, Skipped: 0`
(1591 carried from s17 + 261 from s17-only package + 34 net new from s18).

## Run

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
mvn -q exec:java
```

```
s18: Worktree Isolation -- git worktree per task, 3 new Lead tools, teammate cwd switching
Task directory: <workdir>/.tasks
Worktrees dir:  <workdir>/.worktrees
Scheduled jobs: <workdir>/.scheduled_tasks.json
Mailbox dir:    <workdir>/.mailboxes
Type a question and hit enter. Type q to quit.

s18 >> Create two tasks, then create worktrees for each (bind with task_id). Spawn alice and bob. Watch them auto-claim and work in isolated directories.
```

## Lifecycle diagram

```
Lead: create_worktree("auth-refactor", task_id="task_1234")
   → WorktreeRegistry.create
      → validate_name("auth-refactor")              # null (valid)
      → .worktrees/auth-refactor/ doesn't exist     # ok
      → git worktree add .worktrees/auth-refactor -b wt/auth-refactor HEAD
      → TaskStore.bindTaskToWorktree("task_1234", "auth-refactor")
         → load task, set worktree="auth-refactor", save
         → status stays PENDING                     # still pending!
      → events.jsonl += {"type":"create", ...}
   → "Worktree 'auth-refactor' created at /.../.worktrees/auth-refactor"

spawn_teammate("alice", ...) → teammate thread starts
   → Alice's outer WORK/IDLE loop

   Alice IDLE poll #1:
      scanUnclaimed → task_1234 (status=PENDING, worktree=auth-refactor)
      TaskStore.claim(task_1234, "alice")           # owner=alice
      wtCtx[0] = workdir/.worktrees/auth-refactor   # ← s18: cwd set
      history += <auto-claimed>...</auto-claimed>
      continue outer loop → WORK phase

   Alice WORK:
      bash "echo hi > config.py"
      → Tools.runBash(workdir, wtCtx[0], "echo hi > config.py")
      → config.py created in worktree (NOT in workdir!)
      ...
      complete_task(task_1234)
      → TaskStore.complete                         # status=COMPLETED
      → TaskStore.clearWorktree(task_1234)          # worktree=null
      → wtCtx[0] = null                            # ← s18: cwd cleared
```

## Concurrency model

| Thread | Role | Notes |
|---|---|---|
| REPL (`Main.main`) | Reads user input, runs Lead agent turn under `agentLock` | Calls `consumeInbox` between user turns |
| Teammate thread | Runs one `TeammateRunner.run` in an outer WORK/IDLE loop; has its own `wtCtx` | Daemon thread; exits on `shutdown_request` or 60s idle timeout |
| Cron scheduler | Own thread; ticks every 30s | Same as s14 |
| Cron queue processor | Own thread; tryLocks `agentLock` to deliver fired jobs | Same as s14 |

Worktree create/remove/keep calls are dispatched from the Lead
agent loop under `agentLock`, so no two worktree operations are
concurrent. Teammate worktree cwd switching is **per-instance** —
Alice's `wtCtx` and Bob's `wtCtx` are independent `String[1]`
arrays, no shared state.

## Auto-claim + worktree state machine

```
TaskStore.scanUnclaimed():
  for each task in list():
    if status != PENDING: skip
    if owner != null: skip
    if not canStart(id): skip     ← all deps must be COMPLETED
    add to result
  return result                  ← in file-name order

TeammateRunner.claim_task sub-handler:
  result = TaskStore.claim(task_id, name)
  if "Claimed" in result:
     task = TaskStore.load(task_id)
     if task.worktree:
        wtCtx[0] = workdir/.worktrees/<task.worktree>     ← cwd set
     else:
        wtCtx[0] = null                                  ← cwd = workdir

TeammateRunner.complete_task sub-handler:
  result = TaskStore.complete(task_id)
  TaskStore.clearWorktree(task_id)                       ← binding released
  wtCtx[0] = null                                        ← cwd = workdir

TeammateRunner.bash/read_file/write_file sub-handlers:
  cwd = wtCtx[0] ?? workdir                              ← resolved at call time
  Tools.runBash/Read/Write(workdir, cwd, ...)            ← 4-arg overload
```

## Try-it prompts

1. **Two worktrees, two teammates**:
   `Create two tasks, then create worktrees for each (bind with task_id). Spawn alice and bob. Watch them auto-claim and work in isolated directories.`
2. **Dependency unblock**:
   `Create task A and task B with blockedBy=[A]. Create worktree "auth-wt" for A. Spawn alice. Have her complete A. The Lead can then keep_worktree or remove_worktree.`
3. **Remove safety**:
   `Spawn alice in worktree "auth-wt". Have her write some files. Then call remove_worktree("auth-wt", discard_changes=false). Watch it refuse. Now call remove_worktree("auth-wt", discard_changes=true).`
4. **Keep for review**:
   `Spawn alice in worktree "auth-wt". Have her complete. Then call keep_worktree("auth-wt"). The branch wt/auth-wt is preserved for git diff main.`
5. **Cwd isolation**:
   `Create worktree "ui-wt" for a task. Spawn bob. Watch his bash/read_file/write_file run inside .worktrees/ui-wt/ — not the main workdir.`

## Design notes

1. **`wtCtx` is a `String[1]`, not a `Path` field.** Java records
   and final fields can't be reassigned. A 1-element array is the
   smallest change to allow inner WORK updates without a setter.

2. **Worktree name is a slug, not a path.** The worktree
   *directory* is derived as `workdir/.worktrees/<name>`, but only
   the slug is stored in `Task.worktree`. This matches the Python
   and keeps the JSON clean (no absolute paths in `.tasks/*.json`).

3. **`Task.worktree` is always present in JSON, even when `null`.**
   `@JsonInclude(ALWAYS)` forces the field through Jackson's
   default null-omission. This matches Python's `asdict` behaviour
   and prevents accidental schema drift.

4. **`create_worktree(name, task_id)` does two things in one
   call.** Lead says "create worktree + bind to task" and the
   registry creates the worktree AND calls
   `TaskStore.bindTaskToWorktree`. The status stays `PENDING` so
   the teammate can later auto-claim it.

5. **`bindTaskToWorktree` never changes status.** This is a
   teaching-version choice; the Python does the same. In real CC
   the worktree and task are decoupled — the model just sees both
   in the system prompt and decides what to do.

6. **`remove_worktree` defaults to `discard_changes=false`.** A
   teammate that left uncommitted work will block Lead cleanup
   until Lead explicitly acknowledges the discard. The Python
   does the same; it's a safety net against accidental data loss.

7. **`remove_worktree` runs `git worktree remove --force` and
   `git branch -D wt/<name>` separately.** The `branch -D` may
   fail if the branch is the current branch in detached HEAD —
   but `git worktree remove` already cleaned the worktree, so we
   ignore the branch failure (best-effort cleanup, same as Python).

8. **`WorktreeRegistry.runGit` is a static helper.** It returns a
   `GitResult(ok, output)` record. Tests use it to `git init` a
   fresh repo in `@TempDir` before creating worktrees (the host
   machine must have `git` installed).

9. **No file locking on `events.jsonl`.** The file is opened in
   append mode; POSIX `O_APPEND` makes each write atomic for
   small payloads. Concurrent writes from multiple threads may
   interleave, but each line remains intact. Real CC uses
   `proper-lockfile`; the teaching version accepts the race.

10. **`Tools.runBash/Read/Write` got 4-arg overloads, the 3-arg
    forms delegate with `cwd = workdir`.** This keeps every
    existing call site (Lead's handlers, older tests) working
    without changes. Only the teammate's sub-handlers pass
    `wtCtx[0]` explicitly.

11. **`complete_task` sub-handler also clears the worktree binding.**
    When the task is done, the worktree is no longer "in use" by
    the teammate. Clearing the binding lets the Lead's
    `remove_worktree` succeed without race-condition concerns.

12. **`clearWorktree` is called AFTER `complete`.** Order matters:
    `complete` checks `status == IN_PROGRESS` and reports unblocked
    downstream tasks; `clearWorktree` just nullifies the field.
    If we cleared first, the second `load` (inside `complete`) would
    already see `worktree = null`, which is harmless but
    inconsistent with the "task finishes, worktree release" model.

13. **The 6-arg `Task` constructor is kept for backwards
    compatibility.** Tests written before s18 still construct
    tasks without the `worktree` field. The 7-arg form is the
    canonical one; the 6-arg form delegates with
    `worktree = null`.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `validate_worktree_name` regex | `^[A-Za-z0-9._-]{1,64}$` | identical |
| `run_git(args)` | subprocess.run | `ProcessBuilder` (same 30s timeout, 5000-char cap) |
| `log_event` | append JSONL | same; `@JsonInclude(ALWAYS)` for shape parity |
| `create_worktree` | `git worktree add -b wt/<name> HEAD` | same |
| `bind_task_to_worktree` | set `task.worktree`, keep PENDING | same |
| `remove_worktree` safety | `git status --porcelain` + `git log @{push}..HEAD` | same |
| `keep_worktree` | event log only | same |
| `wt_ctx` per teammate | dict in closure | `String[] wtCtx[0]` instance field |
| Teammate tools cwd | `run_bash(command, cwd=wt_ctx)` | `Tools.runBash(workdir, wtCtx[0] ?? workdir, command)` |
| 3 new Lead tools | create_worktree, remove_worktree, keep_worktree | same |
| Lead tool count | 14 (s17) → 17 (s18) | 17 (s17) → 20 (s18) |
| Teammate sub-tool count | 8 (s17) → 8 (s18) | 8 (s17) → 8 (s18) — bash/read/write gain cwd awareness |
| Real CC's `EnterWorktreeTool` (process.chdir) | not ported | not ported (per-instance wtCtx) |
| Real CC's `AgentTool isolation` (cwdOverridePath) | not ported | not ported (per-instance wtCtx) |
| Real CC's `proper-lockfile` | not used | not used (event log is append-only) |
| Real CC's `useTaskListWatcher` (fs.watch) | not used | not used (sleep-poll continues) |

## Test summary

| File | New tests | Total in s18 |
|---|---|---|
| WorktreeRegistryTest | 17 (all new) | 17 |
| WorktreeToolsTest | 6 (all new) | 6 |
| TaskWorktreeFieldTest | 6 (all new) | 6 |
| TeammateRunnerCwdTest | 5 (all new) | 5 |
| TaskStoreTest | 0 (worktree field) | 19 |
| TaskStoreScanUnclaimedTest | 0 | 9 |
| TaskToolsTest | 0 (worktree field in list) | 13 |
| TeammateRunnerTest | 0 (cwd switching is via subHandlers) | 20 |
| TeamToolsTest | 0 (Lead tool count updated in Main) | 8 |
| AutonomousAgentTest | 0 (auto-claim is unchanged) | 8 |
| ProtocolStateTest | 0 | 4 |
| ProtocolToolsTest | 0 | 11 |
| ProtocolRegistryTest | 0 | 14 |
| AgentLoopTest | 0 | 15 |
| MessageBusTest | 0 | 9 |
| ToolsTest | 0 (cwd overloads) | 11 |
| SystemPromptBuilderTest | 0 | 11 |
| (s12-s15 carry-over) | | 130 |
| **New tests in s18** | **34 new** | |
| **Carried from s17** | | 261 |
| **Total in s18 package** | | **295** |
| **Grand total (all stations)** | | **1886** |

(Test counts include both s17 and s18 packages — both compile and run.)
