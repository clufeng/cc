# s12: Task System — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s12
focuses on a file-persisted task graph (`.tasks/{id}.json`) with
`blockedBy` dependencies, exposed as 5 new tools alongside the 3
basic ones.

Package: `com.hb.cc.s12`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s12.Main
src/main/java/com/hb/cc/s12/
  ├── Main.java              # REPL — instantiates TaskStore
  ├── AgentLoop.java         # Simplified loop (no s11 recovery)
  ├── Task.java              # NEW — record (id, subject, description, status, owner, blockedBy)
  ├── TaskStore.java         # NEW — .tasks/ JSON persistence + canStart/claim/complete
  ├── TaskTools.java         # NEW — 5 task tool handlers + 5 ToolSpecifications
  ├── SystemPromptBuilder.java  # (carried from s11)
  ├── Tools.java             # 3 basic tools (unchanged from s11)
  ├── PathSafety.java        # (copied from s11)
  ├── ToolHandler.java       # (copied from s11)
  └── StreamingPrinter.java  # (copied from s11)
src/test/java/com/hb/cc/s12/
  ├── TaskTest.java              # 8 tests — record invariants
  ├── TaskStoreTest.java         # 19 tests — create/load/list/canStart/claim/complete
  ├── TaskToolsTest.java         # 13 tests — 5 handlers + 5 specs
  ├── AgentLoopTest.java         # 4 tests — happy path, tool use, error, unknown tool
  ├── SystemPromptBuilderTest.java # 10 tests (carried from s11)
  ├── ToolsTest.java             # 10 tests (carried from s11)
  └── PathSafetyTest.java        # 4 tests (carried from s11)
docs/superpowers/plans/2026-06-19-s12-task-system.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s12.*`) |
|---|---|
| `@dataclass Task` | `Task` — Java 17 record with compact-constructor invariants |
| `TASKS_DIR = .tasks/` | `TaskStore.tasksDir()` — `<workdir>/.tasks/` |
| `create_task(...)` | `TaskStore.create(subject, description, blockedBy)` |
| `save_task` / `load_task` | `TaskStore.save(task)` / `TaskStore.load(taskId)` |
| `list_tasks` | `TaskStore.list()` — sorted by id |
| `can_start` | `TaskStore.canStart(taskId)` — missing deps = blocked |
| `claim_task` | `TaskStore.claim(taskId, owner)` — returns user message |
| `complete_task` | `TaskStore.complete(taskId)` — returns user message + unblocked list |
| 5 `run_*` task handlers | `TaskTools.handlers(store)` — `Map<String, ToolHandler>` |
| 5 task tool specs | `TaskTools.specifications()` — `List<ToolSpecification>` |
| Basic agent loop | `AgentLoop.run` — s10-style, no s11 recovery |

---

## The 8 tools

| Tool | Description |
|---|---|
| `bash` | Run a shell command. |
| `read_file` | Read file contents (with optional line limit). |
| `write_file` | Write content to a file. |
| `create_task` | Create a new task with optional `blockedBy` dependencies. |
| `list_tasks` | List all tasks with status, owner, and dependencies. |
| `get_task` | Get full JSON details of a specific task by ID. |
| `claim_task` | Claim a pending task — sets owner, status → in_progress. |
| `complete_task` | Complete an in-progress task; reports newly unblocked downstream. |

The 5 task tools share a single `TaskStore` instance. They're registered
alongside the 3 basic tools via `Main.java`:

```java
List<ToolSpecification> specs = new ArrayList<>();
specs.addAll(Tools.specifications());
specs.addAll(TaskTools.specifications());

TaskStore taskStore = new TaskStore(workdir);
Map<String, ToolHandler> handlers = new LinkedHashMap<>();
handlers.putAll(Tools.handlers(workdir));
handlers.putAll(TaskTools.handlers(taskStore));
```

---

## State machine

```
pending ──claim_task──→ in_progress ──complete_task──→ completed
```

- **`claim_task`**: `pending → in_progress`, sets `owner`. Rejects if
  not `pending` (already in progress or already completed) or if
  any `blockedBy` dependency isn't `completed` (or doesn't exist).
- **`complete_task`**: `in_progress → completed`. Rejects if not
  `in_progress`. After save, scans all `pending` tasks and reports
  any whose `canStart` is now true.

There's no `release_task` (no path back to `pending`). Real CC
implements that for shutdown/crash recovery; the teaching example
omits it.

---

## File format

Each task is a single pretty-printed JSON file at
`<workdir>/.tasks/<id>.json`:

```json
{
  "id" : "task_1750297200123_4567",
  "subject" : "setup database schema",
  "description" : "tables for users and orders",
  "status" : "PENDING",
  "owner" : null,
  "blockedBy" : [ ]
}
```

`@JsonInclude(ALWAYS)` on every record component ensures `null` `owner`
is still serialized (matches Python's `asdict(task)` behaviour).

The `TaskStore` creates the `.tasks/` directory on construction if
it doesn't exist. The Jackson `ObjectMapper` uses
`INDENT_OUTPUT` for human-readable files (the user can `cat` them).

---

## What's preserved from s11

- The streaming chat pipeline (`StreamingPrinter` + `SystemPromptBuilder`).
- The section-based prompt assembly (4 sections: identity, tools, workspace, memory).
- The cache-on-unchanged-context pattern for system prompt.
- `PathSafety` rejects paths escaping the workdir.

## What's dropped from s11 (per the teaching example)

The teaching example strips s11's full error recovery to focus on
the task system:

- ❌ `RecoveryState` / `RetryPolicy` / `ReactiveCompact` — s11's three
  recovery classes are gone.
- ❌ `max_tokens` escalation (8K → 64K) and continuation prompt —
  truncated responses now just end the loop.
- ❌ 429/529 exponential backoff and fallback model switching.
- ❌ Prompt-too-long reactive compact.

This is a deliberate choice in the teaching material. In real CC
(`utils/tasks.ts` vs `query.ts`'s `withRetry`), the task layer and
the error-recovery layer are independent and compose naturally.
The teaching example keeps the layers separate so the student
focuses on one concern per station.

If the s12 teaching code hits `max_tokens` or `prompt_too_long`,
the agent will likely return a short/truncated response. s13+ may
reintroduce recovery paths as needed.

---

## What's new in s12

- **`Task`** — Java 17 record with 6 fields, JSON-friendly.
- **`TaskStore`** — file-persisted graph, with `canStart`/`claim`/`complete`.
- **`TaskTools`** — 5 task tool handlers + 5 `ToolSpecification`s.
- **`AgentLoop` is simplified** — no recovery, no `RetryPolicy` args.
- **`Main`** wires 8 tools (3 + 5) and prints the task directory on startup.

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s12.Main)
```

You'll see the task directory printed on startup:
```
s12: Task System — file-persisted task graph with blockedBy dependencies
Task directory: /path/to/your/workdir/.tasks
```

## Try it

Try these prompts in the REPL:

1. `Create tasks: setup database schema, create API endpoints (depends on schema), write tests (depends on endpoints), write docs (depends on schema)`
   → Watch the [create] lines; the LLM should call `create_task` 4 times.
   The `.tasks/` directory should now have 4 JSON files.

2. `List all tasks and their statuses`
   → Watch for ○/●/✓ icons and `blockedBy: ...` lines.

3. `Claim the first unblocked task and complete it`
   → Should claim "setup database schema" (no deps), then complete it.
   The next task (endpoints) should now be unblocked.

4. `List tasks again — which ones are now unblocked?`
   → The schema task should be ✓ completed, endpoints/docs should be
   ○ pending with their `blockedBy` cleared (i.e. all deps are now
   completed).

5. **Check the disk**:
   ```sh
   ls -la .tasks/
   cat .tasks/task_<id>.json | head -20
   ```
   You should see one JSON file per created task, each pretty-printed.

---

## Notes on the design

- **Idempotent .tasks/ creation**: `new TaskStore(workdir)` calls
  `Files.createDirectories(.tasks/)` — it succeeds whether or not the
  directory already exists. No need for a separate init step.

- **Missing dependency is "blocked", not an error**: `canStart` returns
  `false` when a `blockedBy` id has no file. This is safer than
  throwing — a typo in a dep id just keeps the task locked.

- **`Task.Status` is an enum, not a free string**: stronger typing than
  the Python version. New statuses would require a code change, but
  the existing 3 are exactly the ones the state machine expects.

- **Sorted by id, not by mtime**: `list()` sorts lexically by filename.
  Since IDs begin with the unix timestamp, this is effectively creation
  order. `mtime` would be unreliable (e.g. after a `complete_task`
  re-saves the same file).

- **No file locking**: real CC uses `proper-lockfile` for concurrent
  claim. The teaching example omits this — single-agent use only.

- **No LLM-based compaction**: `TaskStore` keeps full task data, not
  summarized versions. Real CC sometimes summarizes old completed
  tasks to save context; the teaching example doesn't.

---

## Test summary

| Class | Tests | Notes |
|---|---|---|
| `TaskTest` | 8 | record invariants: id/subject required, defaults, immutability |
| `TaskStoreTest` | 19 | create/load/list/canStart/claim/complete + multi-step unblocking |
| `TaskToolsTest` | 13 | 5 specs + 5 handlers + 3 spec-shape tests |
| `AgentLoopTest` | 4 | happy path, tool use, error, unknown tool |
| `SystemPromptBuilderTest` | 10 | (carried from s11) |
| `ToolsTest` | 10 | (carried from s11) |
| `PathSafetyTest` | 4 | (carried from s11) |
| **s12 total** | **68** | (40 new + 28 copies) |

Plus regression for s02..s11: 560 tests. **Grand total: 628 tests, 0 failures.**
