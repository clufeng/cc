# s18: Worktree Isolation — Java/Maven port

> Implements **per-task git worktrees** from
> `learn-claude-code/s18_worktree_isolation/` in Java 17, Maven, and
> langchain4j 1.16.2. Adds 3 new Lead tools (create_worktree,
> remove_worktree, keep_worktree — total 20 Lead tools), a `worktree`
> field on `Task`, an `events.jsonl` audit log, and per-teammate
> `wt_ctx` cwd switching for the bash/read_file/write_file sub-tools.

## Problem

In s17, Alice and Bob share the same working directory. Both call
`write_file("config.py", ...)`. They overwrite each other, and you
can't tell which change is whose. s15–s17 solved "who does what" (task
system) and "how do they talk" (message bus) but not "where do they
work."

## Approach (matches Python teaching example exactly)

| Layer | What it does | Why |
|---|---|---|
| `WorktreeRegistry` (new helper) | `create(name, taskId)`, `remove(name, discardChanges)`, `keep(name)`, `list()`, with a `validateName(name)` step. Wraps `git worktree add/remove` + `git branch -D` + an `events.jsonl` audit log. | Single helper that all 3 worktree tools roll up. Mirrors the Python's module-level functions. |
| `Task.worktree` field (record change) | New optional field on the Task record. Defaults to `null`. | Bind a task to a worktree name. Status stays PENDING so a teammate can auto-claim. |
| `TaskStore.bindTaskToWorktree(taskId, wtName)` | Set `task.worktree`; keep status PENDING. | Lead can create tasks + worktrees first, teammates auto-claim later. |
| `TaskStore.clearWorktree(taskId)` | Set `task.worktree = null`; keep status. | Used by `complete_task` to release the binding when a teammate finishes. |
| 3 new Lead tools | `create_worktree`, `remove_worktree`, `keep_worktree`. Wired into the Lead's tool list (17 → 20). | Lead can pre-allocate worktrees, then either keep them for review or remove them. |
| `TeammateRunner` per-instance `wtCtx` | `String[]` holder for the teammate's current worktree path. Updated by `claim_task` (sets from `task.worktree`) and `complete_task` (clears). | Lets `bash`/`read_file`/`write_file` sub-tools run in the bound worktree. |
| `Tools.runBash/Read/Write` accept `Path cwd` | New optional 4-arg overloads. Default `cwd` = `workdir`. | Same tool impls serve both Lead (workdir) and teammate (wt). |
| `events.jsonl` lifecycle audit | Append-only file at `<workdir>/.worktrees/events.jsonl`. Records `create`/`remove`/`keep` events with timestamps. | Real CC's audit log; we mirror it (no index — just line-delimited JSON). |

### Threading model (delta from s17)

```
REPL thread (Main)                  ← unchanged from s17
   ↓ agentLock.lock()
AgentLoop.run(history)              ← unchanged from s17

TeammateRunner.run(role, prompt)    ← s18: wtCtx[0] = Path | null
   while !exit:
     identity-reinject if history shrank
     WORK phase (≤ 10 rounds):
        bash/read/write handlers now resolve cwd = wtCtx[0] ?? workdir
        claim_task handler sets wtCtx[0] from task.worktree
        complete_task handler clears wtCtx[0]
     IDLE phase: idlePoll (auto-claim re-reads task.worktree, sets wtCtx[0])
```

### Why per-instance `wtCtx` (not a static map)

The `wtCtx` is a single-element array held by each `TeammateRunner`
instance. Two teammates in two threads each have their own runner;
they each have their own `wtCtx`. A static map would force
synchronization; an instance field doesn't.

### Why `Task.worktree` is a string (not a `Path`)

The worktree name is a slug (`[A-Za-z0-9._-]{1,64}`), not an absolute
path. The path is derived as `WORKTREES_DIR / name`. This matches
the Python's design and keeps the JSON serialization clean (no
absolute paths in the task file).

### Why `WorktreeRegistry` is a class (not a static helper)

The Python's `create_worktree` and friends are module-level
functions that close over `WORKDIR` and `WORKTREES_DIR`. Java port
needs an object so tests can inject a custom workdir (e.g. a
`@TempDir`). The class is constructed with `new WorktreeRegistry(workdir)`.

## File map

### New files

| Path | Purpose |
|---|---|
| `src/main/java/com/hb/cc/s18/WorktreeRegistry.java` | `validateName(name)`, `create(name, taskId)`, `remove(name, discardChanges)`, `keep(name)`, `list()`, `worktreesDir()`. Wraps git + writes to `events.jsonl`. |
| `src/main/java/com/hb/cc/s18/WorktreeTools.java` | 3 Lead tool specs + handlers that delegate to `WorktreeRegistry`. |
| `src/main/java/com/hb/cc/s18/WorktreeEvent.java` | Record for one event line in `events.jsonl` (type, worktree, taskId, ts). |
| `src/test/java/com/hb/cc/s18/WorktreeRegistryTest.java` | 9 tests: validateName (5 cases), create, remove, keep, list, events log, name mismatch. |
| `src/test/java/com/hb/cc/s18/WorktreeToolsTest.java` | 6 tests: spec count, handler dispatches for create/remove/keep + error path. |
| `src/test/java/com/hb/cc/s18/TaskWorktreeFieldTest.java` | 5 tests: Task constructor accepts worktree, bindTaskToWorktree sets it, complete clears it, list still shows it, scanUnclaimed doesn't filter on it. |
| `src/test/java/com/hb/cc/s18/TeammateRunnerCwdTest.java` | 6 tests: claim with worktree sets wtCtx, complete clears wtCtx, bash uses wt path, bash falls back to workdir when no worktree. |
| `docs/superpowers/plans/2026-06-19-s18-worktree-isolation.md` | This file. |
| `doc/s18_worktree_isolation/README.java.md` | Java-specific run guide. |

### Updated files

| Path | Change |
|---|---|
| `src/main/java/com/hb/cc/s18/Task.java` | + `worktree` field (last component of the record). Default `null`. |
| `src/main/java/com/hb/cc/s18/TaskStore.java` | + `bindTaskToWorktree(id, name)`, `clearWorktree(id)`. `create()` keeps `worktree=null`. `list()` sorts by id as before. |
| `src/main/java/com/hb/cc/s18/Tools.java` | `runBash`, `runRead`, `runWrite` gain an optional 4th `Path cwd` parameter (default = `workdir`). Existing call sites unchanged. |
| `src/main/java/com/hb/cc/s18/TeammateRunner.java` | + `wtCtx[0] = Path | null`. `claim_task` sub-handler sets it from `task.worktree`; `complete_task` clears it. `bash`/`read_file`/`write_file` sub-handlers resolve cwd from `wtCtx[0] ?? workdir`. |
| `src/main/java/com/hb/cc/s18/Main.java` | + `WorktreeRegistry registry = new WorktreeRegistry(workdir);`. Wire `WorktreeTools.specifications()` and `WorktreeTools.handlers(...)` into the Lead's 20-tool list. Banner updated. |
| `pom.xml` | `mainClass` → `com.hb.cc.s18.Main`. |

## API contracts

### `WorktreeRegistry.validateName(String name)` → `String | null`

Returns the error message if the name is invalid, `null` if valid.
Rules (matches Python exactly):

- Empty → `"Worktree name cannot be empty"`
- `name == "."` or `".."` → `"'<n>' is not a valid worktree name"`
- Doesn't match `^[A-Za-z0-9._-]{1,64}$` → `"Invalid worktree name '...': only letters, digits, dots, underscores, dashes (1-64 chars)"`
- Otherwise `null`

### `WorktreeRegistry.create(String name, String taskId)` → `String`

1. `validateName(name)` — return `"Error: " + msg` if invalid.
2. If `<workdir>/.worktrees/<name>/` already exists → return `"Worktree '<name>' already exists at <path>"`.
3. Run `git worktree add <path> -b wt/<name> HEAD` (capture stdout+stderr; truncate to 5000 chars).
4. If git failed → return `"Git error: <output>"`.
5. If `taskId` is non-blank → call `TaskStore.bindTaskToWorktree(taskId, name)`.
6. Append a `create` event to `<workdir>/.worktrees/events.jsonl`.
7. Return `"Worktree '<name>' created at <path>"`.

### `WorktreeRegistry.remove(String name, boolean discardChanges)` → `String`

1. `validateName(name)`.
2. If worktree dir doesn't exist → `"Worktree '<name>' not found"`.
3. If `!discardChanges`:
    - Count uncommitted files via `git status --porcelain` (in worktree dir).
    - Count unpushed commits via `git log @{push}..HEAD --oneline` (in worktree dir).
    - If both `0` → safe to remove without `discard_changes`.
    - If git status fails → return `"Cannot verify worktree '<name>' status. Use discard_changes=true to force removal."`.
    - If `files > 0` or `commits > 0` → return a friendly error listing the counts and pointing at `discard_changes=true`.
4. Run `git worktree remove <path> --force`. If failed → return failure.
5. Run `git branch -D wt/<name>`. (Best-effort — branch may be the current branch in detached HEAD mode, which `git worktree remove` already cleaned up; the `-D` is defensive.)
6. Append a `remove` event.
7. Return `"Worktree '<name>' removed"`.

### `WorktreeRegistry.keep(String name)` → `String`

1. `validateName(name)`.
2. Append a `keep` event.
3. Return `"Worktree '<name>' kept for review (branch: wt/<name>)"`.

### `WorktreeRegistry.list()` → `List<String>`

Returns worktree names (slugs), one per subdirectory of
`<workdir>/.worktrees/` excluding `events.jsonl`.

### `WorktreeRegistry.worktreesDir()` → `Path`

Returns the worktrees directory (e.g. `<workdir>/.worktrees`).

### `WorktreeRegistry.worktreePath(String name)` → `Path`

Returns `<workdir>/.worktrees/<name>` (used by teammates for cwd).

### `TaskStore.bindTaskToWorktree(String taskId, String worktreeName)` → `void`

Loads the task, sets `worktree = worktreeName`, saves. Does NOT
change status. Throws `IOException` if task file is missing.

### `TaskStore.clearWorktree(String taskId)` → `void`

Loads the task, sets `worktree = null`, saves. Does NOT change
status. Throws `IOException` if task file is missing.

### `Task` record change

Add a 7th component:

```java
public record Task(
        @JsonInclude(JsonInclude.Include.ALWAYS) String id,
        @JsonInclude(JsonInclude.Include.ALWAYS) String subject,
        @JsonInclude(JsonInclude.Include.ALWAYS) String description,
        @JsonInclude(JsonInclude.Include.ALWAYS) Status status,
        @JsonInclude(JsonInclude.Include.ALWAYS) String owner,
        @JsonInclude(JsonInclude.Include.ALWAYS) List<String> blockedBy,
        @JsonInclude(JsonInclude.Include.ALWAYS) String worktree) {   // s18
```

Backwards compatibility: the existing 6-arg `Task` calls all use
`null` for the new field. The TaskStore's `create()` method passes
`null` so the new field never blocks existing tests.

### `Tools.runBash/Read/Write` with `Path cwd`

Add an overload that takes `Path cwd`. The existing 3-arg overload
delegates to the 4-arg form with `cwd = workdir`. Java's
single-class method overloading handles this cleanly.

```java
public static String runBash(Path workdir, String command) {
    return runBash(workdir, workdir, command);
}
public static String runBash(Path workdir, Path cwd, String command) { ... }
```

Same pattern for `runRead` and `runWrite`. `PathSafety.safePath`
already accepts the base directory, so no change there.

## Concurrency & test-ability

- `WorktreeRegistry` is **not thread-safe** internally. Real CC runs
  multiple `git worktree` operations in parallel; we don't. The
  Lead's three tools (create/remove/keep) are called sequentially
  from the Lead agent loop under `agentLock`.
- **Git is a real dependency.** Tests use a `@TempDir` and rely on
  the host having `git` installed (CI/dev machines do). Tests
  create worktrees in temp dirs so the host repo is not polluted.
  Each test cleans up with `remove(name, discardChanges=true)` to
  handle the "current branch" case.
- **No events.jsonl locking.** The file is opened in append mode;
  interleaved writes from concurrent threads may interleave JSON
  lines, but each line is atomic at the OS level (POSIX `O_APPEND`
  on a regular file is atomic for small writes). The teaching
  version accepts this.
- **`TeammateRunner.wtCtx` is per-instance.** No shared state
  between teammates.

## RED→GREEN task breakdown

| Task | Order | Tests added | Required state |
|---|---|---|---|
| 123. Write this plan | 1 | 0 | Plan file present |
| 124. Scaffold s18 + carry over s17 | 2 | 0 (all 1591 still pass) | Working tree is clean s17 baseline; `mvn -q test` shows 1591 green |
| 125. RED: failing tests | 3 | 26 new (in s18 only) | `mvn test-compile` fails with 4 "找不到符号" errors: `WorktreeRegistry`, `WorktreeTools`, `bindTaskToWorktree`, `WorktreeEvent` |
| 126. GREEN: WorktreeRegistry + 3 Lead tools + Task.worktree | 4 | 26/26 pass | s18 production code compiles; s17 1591 still pass |
| 127. GREEN: TeammateRunner wtCtx | 5 | 26/26 still pass + TeammateRunnerCwdTest 6/6 | s18 cwd tests pass |
| 128. GREEN: wire Main + verify + README | 6 | 1591 + 26 = 1617 | Final `mvn -q test` shows all green; 3 conventional commits |

## Lifecycle diagrams

### Create + bind

```
Lead: create_worktree("auth-refactor", task_id="task_1234")
   → WorktreeRegistry.create
      → validate_name("auth-refactor")            # null (valid)
      → .worktrees/auth-refactor/ doesn't exist   # ok
      → git worktree add .worktrees/auth-refactor -b wt/auth-refactor HEAD
      → TaskStore.bindTaskToWorktree("task_1234", "auth-refactor")
         → load task, set worktree="auth-refactor", save
         → status stays PENDING                   # still pending!
      → events.jsonl += {"type":"create", ...}
   → "Worktree 'auth-refactor' created at /.../.worktrees/auth-refactor"
```

### Teammate auto-claim

```
Teammate IDLE: idlePoll finds task_1234 (status=PENDING, unowned)
   → TaskStore.claim(task_1234, "alice")
      → owner=alice, status=IN_PROGRESS
   → TeammateRunner.wtCtx[0] = .worktrees/auth-refactor
   → history += <auto-claimed>...</auto-claimed>
   → outer loop continues → WORK phase
   → bash handler sees wtCtx[0] != null → uses worktree cwd
   → Alice works in her own branch
```

### Keep vs Remove

```
Lead (after Alice finishes): keep_worktree("auth-refactor")
   → events.jsonl += {"type":"keep", ...}
   → "Worktree 'auth-refactor' kept for review (branch: wt/auth-refactor)"
   → Branch wt/auth-refactor is preserved for `git diff main` review

Lead (decided not to keep): remove_worktree("auth-refactor", discard_changes=false)
   → git status --porcelain → 3 files (uncommitted)
   → return "Worktree 'auth-refactor' has 3 uncommitted file(s) ... Use discard_changes=true to force removal"

Lead (decided to discard): remove_worktree("auth-refactor", discard_changes=true)
   → git worktree remove --force
   → git branch -D wt/auth-refactor
   → events.jsonl += {"type":"remove", ...}
```

## Edge cases

1. **Worktree name ".." or "." → reject** (path traversal).
2. **Worktree name with `/` or spaces → reject** (regex doesn't match).
3. **Worktree dir already exists → return "already exists"** without running git.
4. **Git not installed → "Git error: ..."** is returned (caller surfaces to Lead).
5. **Worktree with no HEAD (empty repo) → git worktree add fails** with "fatal: invalid reference: HEAD". Return the error verbatim.
6. **Remove worktree with current branch checked out → `git worktree remove --force` succeeds**, but `git branch -D wt/<name>` fails because the branch is checked out somewhere. We accept the failure of branch -D and continue (the worktree is gone; the branch may be in a "dangling" state — same as the Python).
7. **bindTaskToWorktree on a non-existent task → IOException** (propagated; surface to Lead as error message).
8. **Multiple teammates auto-claim the same worktree-bound task** — the TaskStore's owner check (s17) prevents double-claim. The first to claim sets `owner=alice`, the second sees the owner check fail. Only one teammate has `wtCtx[0]` pointing at the worktree.
9. **Teammate claims a task with NO worktree** → `wtCtx[0]` is set to `null`; bash/read/write fall back to `workdir` (same as before s18).
10. **Complete task → clearWorktree runs as part of complete** — releases the worktree binding so the Lead's `remove_worktree` doesn't fail because the worktree is "in use."

## Scaffolding instructions (for the next session)

1. **Copy s17 package to s18** using `cp -r src/main/java/com/hb/cc/s17 src/main/java/com/hb/cc/s18` and same for tests.
2. **Update package declarations** in all s18 files from `com.hb.cc.s17` to `com.hb.cc.s18`.
3. **Update Main.java** banner to mention s18; update Lead tool list (20 instead of 17).
4. **Update pom.xml** mainClass to `com.hb.cc.s18.Main`.
5. **Run `mvn -q test`** — should show 1591 green (all s17 tests pass against the s18 package unchanged).
6. **Add RED tests** in `src/test/java/com/hb/cc/s18/`.
7. **Run `mvn -B test-compile`** — should fail with 4 "找不到符号" errors.
8. **Add production code** in the order: `Task` (add worktree field) → `TaskStore` (add bind/clear) → `WorktreeEvent` → `WorktreeRegistry` → `WorktreeTools` → `TeammateRunner` (add wtCtx) → `Tools` (add cwd overloads) → `Main` (wire tools).
9. **Run `mvn -q test`** — should show 1617 green.
10. **3 conventional commits** in order: `docs(s18): add implementation plan` → `feat(s18): add worktree isolation — git worktree per task, task binding, 3 new tools` → `docs(s18): add Java README`.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `validate_worktree_name` regex | `^[A-Za-z0-9._-]{1,64}$` | identical |
| `run_git(args)` | subprocess.run | `ProcessBuilder` (same 30s timeout) |
| `log_event` | append JSONL | same |
| `create_worktree` | `git worktree add -b wt/<name> HEAD` | same |
| `bind_task_to_worktree` | set `task.worktree`, keep PENDING | same |
| `remove_worktree` safety check | `git status --porcelain` + `git log @{push}..HEAD` | same |
| `keep_worktree` | event log only | same |
| `wt_ctx` per teammate | dict in closure | `String[] wtCtx[0]` instance field |
| Teammate tools cwd | `run_bash(command, cwd=wt_ctx)` | `Tools.runBash(workdir, wtCtx[0] ?? workdir, command)` |
| 3 new Lead tools | create_worktree, remove_worktree, keep_worktree | same |
| Lead tool count | 14 (s17) → 17 (s18) | 17 (s17) → 20 (s18) |
| Teammate sub-tool count | 8 (s17) → 8 (s18) | 8 (s17) → 8 (s18) — bash/read/write gain cwd awareness, no new tools |
| Real CC's `EnterWorktreeTool` | process.chdir | not ported (no process-level switch) |
| Real CC's `AgentTool isolation` | cwdOverridePath | not ported (per-instance wtCtx instead) |
| Real CC's `proper-lockfile` | not used | not used (event log is append-only) |
| Real CC's `useTaskListWatcher` (fs.watch) | not used | not used (sleep-poll continues) |

## Notes for the implementer

- **Don't** make `WorktreeRegistry` global. Pass it through `Main`
  to `WorktreeTools.handlers(registry)`. Tests can use `@TempDir`.
- **Don't** add git locking. Real CC uses `proper-lockfile`; we
  accept the race window and document it.
- **Don't** add a `Worktree` record. The worktree name is a string;
  the path is derived. Less code, fewer migration headaches.
- **Don't** add new event types beyond `create`/`remove`/`keep`.
  Real CC has more (`enter`, `exit`, `merge`); we keep it minimal.
- **Do** match the Python's exact error messages. The teaching
  example's "Cannot verify worktree '...' status" is verbatim
  important for test assertions.
- **Do** use `Path cwd` (not String) in `Tools.runBash/Read/Write`.
  Java has proper Path support; the Python uses a Path object.
- **Do** use `String[] wtCtx[0]` (not `Path[]`) for the
  `TeammateRunner` worktree path holder. It's a single mutable
  slot; an array is the smallest change to a final-field class.
- **Do** clear `wtCtx[0]` in `complete_task` (not just on
  `submit_plan` or "after WORK"). The teaching example clears it
  on every complete, even if the next task also has a worktree.
- **Do** verify `mvn -q test` shows 1617 green (1591 + 26 new) at
  the end. Anything less means a regression.
