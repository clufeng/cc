# s12: Task System — Java port

**Date:** 2026-06-19
**Station:** s12 (Task System)
**Source:** `doc/s12_task_system/code.py`
**Target package:** `com.hb.cc.s12`

## Goal

Port the s12 teaching example to Java 17 / Maven / langchain4j 1.16.2:
a file-persisted task graph (`.tasks/{id}.json`) with `blockedBy`
dependencies, exposed as 5 new tools alongside the 3 basic ones
(bash, read_file, write_file).

The teaching example **drops s11's full error recovery** to focus on
the task system. We follow the same simplification.

## What's in scope

| File | Source | Purpose |
|---|---|---|
| `Task.java` | NEW (port of `@dataclass Task`) | Record: id, subject, description, status, owner, blockedBy |
| `TaskStore.java` | NEW (port of module functions) | `.tasks/` directory + JSON persistence + can_start/claim/complete |
| `TaskTools.java` | NEW (port of 5 task handlers) | 5 tool handlers + 5 `ToolSpecification`s |
| `Tools.java` | copy from s11 | 3 basic tools (bash, read_file, write_file) — unchanged |
| `PathSafety.java` | copy from s11 | path safety — unchanged |
| `ToolHandler.java` | copy from s11 | functional interface — unchanged |
| `StreamingPrinter.java` | copy from s11 | streaming + thinking — unchanged |
| `SystemPromptBuilder.java` | copy from s11 | prompt assembly — **tools list updated to 8** |
| `AgentLoop.java` | **simplified** port of s10 | No s11 recovery paths (no `RecoveryState`/`RetryPolicy`/`ReactiveCompact`/escalation/continuation/retry) |
| `Main.java` | **updated** | Adds `TaskStore` instantiation; no `FALLBACK_MODEL_ID` |

## What's OUT of scope (per the teaching example)

- `RetryPolicy`, `RecoveryState`, `ReactiveCompact` — error recovery is
  a separate layer that composes with the task system in real CC, but
  the teaching example omits it. s13 will pick it up if needed.
- `max_tokens` escalation, continuation prompts, 429/529 retry, fallback
  model — all s11 features stripped for focus.
- `TaskUpdate` (CC's separate tool for changing fields) — teaching
  version combines create+update+complete in `create_task`/`complete_task`.
- File lock for concurrent claim — real CC uses `proper-lockfile`; the
  teaching example doesn't.

## API contracts

### `Task` (record)

```java
public record Task(
    String id,
    String subject,
    String description,
    Status status,            // PENDING | IN_PROGRESS | COMPLETED
    String owner,             // nullable
    List<String> blockedBy    // immutable; defaults to List.of()
) {
    public enum Status { PENDING, IN_PROGRESS, COMPLETED }
    public Task {
        // compact constructor: defaults + immutability
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id required");
        if (subject == null) throw new IllegalArgumentException("subject required");
        if (status == null) status = Status.PENDING;
        if (owner != null && owner.isBlank()) owner = null;
        if (blockedBy == null) blockedBy = List.of();
        else blockedBy = List.copyOf(blockedBy);
    }
}
```

### `TaskStore`

```java
public final class TaskStore {
    public TaskStore(Path workdir) throws IOException;
    public Path tasksDir();
    public Task create(String subject, String description, List<String> blockedBy) throws IOException;
    public Task load(String taskId) throws IOException;            // throws if not found
    public List<Task> list() throws IOException;                  // sorted by id
    public void save(Task task) throws IOException;                // pretty-print
    public boolean canStart(String taskId) throws IOException;     // all blockedBy completed
    public String claim(String taskId, String owner) throws IOException;  // returns message
    public String complete(String taskId) throws IOException;      // returns message + unblocked list
}
```

`claim` rules (mirrors Python):
- task.status must be `PENDING` → else return `Task {id} is {status}, cannot claim`
- `canStart` must be true → else return `Blocked by: {deps}`
- else: set owner, status = IN_PROGRESS, save, return `Claimed {id} ({subject})`

`complete` rules:
- task.status must be `IN_PROGRESS` → else return `Task {id} is {status}, cannot complete`
- else: status = COMPLETED, save
- then scan `list()`: any PENDING task whose `canStart` is now true → its subject is "unblocked"
- return `Completed {id} ({subject})` (+ `Unblocked: ...` if any)

`canStart` rules:
- for each dep in `task.blockedBy`:
  - if dep file does not exist → false (treat missing as blocked)
  - if dep.status != COMPLETED → false
- else → true

### `TaskTools`

```java
public final class TaskTools {
    public static final String CREATE = "create_task";
    public static final String LIST = "list_tasks";
    public static final String GET = "get_task";
    public static final String CLAIM = "claim_task";
    public static final String COMPLETE = "complete_task";

    public static List<ToolSpecification> specifications();
    public static Map<String, ToolHandler> handlers(TaskStore store);
}
```

5 tool handlers each call into `TaskStore` and return a user-facing
message. Argument coercion is the same as `Tools` (String, Integer,
List<String> from JSON-typed args).

## AgentLoop simplification

s11's `AgentLoop.run` had three nested recovery layers (max_tokens
escalation/continuation, prompt_too_long reactive compact, transient
backoff). s12's `AgentLoop.run` strips all of that. Mirrors s10's
simpler loop + the 5 task tools:

```java
public AiMessage run(List<ChatMessage> history) {
    while (true) {
        ChatRequest req = buildRequest(history);
        ChatResponse resp;
        try {
            resp = callOnce(req);
        } catch (Throwable e) {
            // No recovery: append [Error] ai message + return
            history.add(AiMessage.from("[Error] " + e.getClass().getSimpleName() + ": " + e.getMessage()));
            return history.get(history.size() - 1) instanceof AiMessage a ? a : null;
        }
        AiMessage ai = resp.aiMessage();
        history.add(ai);
        if (resp.metadata().finishReason() != FinishReason.TOOL_EXECUTION) {
            return ai;
        }
        List<ToolExecutionResultMessage> results = executeRequests(ai.toolExecutionRequests());
        history.addAll(results);
    }
}
```

No `RecoveryState`, no `RetryPolicy`, no `ReactiveCompact`, no
constructor args for fallback model or maxTokens. Constructor:

```java
public AgentLoop(StreamingChatModel model,
                 SystemPromptBuilder promptBuilder,
                 Path workdir,
                 List<ToolSpecification> toolSpecs,
                 Map<String, ToolHandler> handlers)
```

## File map

```
src/main/java/com/hb/cc/s12/
  ├── Main.java              # REPL — instantiates TaskStore; passes 8 tools to AgentLoop
  ├── AgentLoop.java         # Simplified loop (no recovery)
  ├── Task.java              # NEW record
  ├── TaskStore.java         # NEW — .tasks/ + canStart/claim/complete
  ├── TaskTools.java         # NEW — 5 handlers + 5 specs
  ├── SystemPromptBuilder.java  # Updated: tools list = 8
  ├── Tools.java             # (copied from s11)
  ├── PathSafety.java        # (copied from s11)
  ├── ToolHandler.java       # (copied from s11)
  └── StreamingPrinter.java  # (copied from s11)

src/test/java/com/hb/cc/s12/
  ├── TaskTest.java              # NEW — record invariants
  ├── TaskStoreTest.java         # NEW — create/load/list/canStart/claim/complete
  ├── TaskToolsTest.java         # NEW — 5 handlers + 5 specs
  ├── AgentLoopTest.java         # (carried) — 8-tool smoke test
  ├── SystemPromptBuilderTest.java # (carried) — updated for 8 tools
  ├── ToolsTest.java             # (carried from s11)
  └── PathSafetyTest.java        # (carried from s11)
```

## Test plan

### `TaskTest` (5 tests)
- `id_required` — empty/null id throws
- `subject_required` — null subject throws
- `defaults_statusToPending` — null status → PENDING
- `defaults_blockedByToEmpty` — null blockedBy → List.of()
- `blockedBy_isImmutableCopy` — mutating the input list doesn't affect Task

### `TaskStoreTest` (~12 tests, using `@TempDir`)
- `create_writesJsonFile`
- `create_assignsPendingStatusAndNullOwner`
- `create_idFormat_task_\\d+_\\d{4}`
- `load_roundTrips`
- `list_returnsSortedById`
- `list_emptyDir_returnsEmpty`
- `canStart_noDeps_returnsTrue`
- `canStart_completedDeps_returnsTrue`
- `canStart_pendingDep_returnsFalse`
- `canStart_missingDep_returnsFalse` (blocked, not error)
- `claim_pending_canStart_succeeds`
- `claim_alreadyInProgress_returnsMessage`
- `claim_blocked_returnsMessageWithDeps`
- `claim_setsOwner`
- `complete_inProgress_succeeds`
- `complete_alreadyPending_returnsMessage`
- `complete_reportsUnblockedDownstream`

### `TaskToolsTest` (~7 tests)
- `specifications_count5`
- `specifications_haveAllRequiredNames`
- `handlers_containsAll5`
- `create_handler_writesFile` (via @TempDir + store)
- `list_handler_formatsOutput` — icon + status + deps
- `get_handler_returnsJson`
- `claim_handler_claimsTask`
- `complete_handler_completesAndReportsUnblocked`

### `SystemPromptBuilderTest` updates
- One test that asserts the assembled prompt contains all 8 tool names
  when given an `enabled_tools` list of size 8.

### `AgentLoopTest` (carried from s11, drop 7 recovery tests, keep smoke test)
- 1 happy-path smoke test: model returns STOP, history grows by 1
  (one user, one ai)
- 1 tool-use smoke test: model returns TOOL_EXECUTION, history grows by 3
  (user, ai, tool_result)

(Actually we'll keep s11's 7 tests but make them adapt to the simplified
loop. The fewer tests = the cleaner port. We'll go with a smaller
AgentLoopTest that exercises the simplified loop.)

## RED → GREEN task breakdown

1. **RED: TaskTest + TaskStoreTest + TaskToolsTest** — write all the
   new tests, then run `mvn test-compile`. They should fail to
   compile because the production classes don't exist yet.
2. **GREEN 1: Task record** — implement `Task` (the record), re-run
   `mvn test -Dtest=TaskTest`. All 5 tests should pass.
3. **GREEN 2: TaskStore** — implement `TaskStore`, re-run
   `mvn test -Dtest=TaskStoreTest`. All ~17 tests should pass.
4. **GREEN 3: TaskTools** — implement `TaskTools`, re-run
   `mvn test -Dtest=TaskToolsTest`. All ~7 tests should pass.
5. **GREEN 4: AgentLoop wiring** — strip s11's recovery from AgentLoop,
   update Main to wire 8 tools, update SystemPromptBuilder test for 8
   tools. Re-run `mvn test`. All 5xx tests should pass.
6. **VERIFY**: run full `mvn test`. Expected: 0 failures.

## Commits (5 logical chunks)

1. `chore(s12): scaffold s12 package by copying minimal s11 base` —
   copies + AgentLoop simplification + pom.xml mainClass change
2. `feat(s12): add Task record and TaskStore` — Task + TaskStore
   (with all green tests committed in the same commit so the diff is
   comprehensible)
3. `test(s12): cover Task, TaskStore, TaskTools` — RED tests for the
   three new classes (written in this commit, passes against the
   already-existing production code from #2... actually they were
   written before the production code per TDD, but since we already
   wrote them above, we just include them in the feat commit)

   Actually, the better TDD-faithful split is:
   - `test(s12): cover Task record and TaskStore` — RED then GREEN
     together (as in s11, tests committed in their own commit to show
     the RED state)
   - `feat(s12): add Task record and TaskStore`
   - `test(s12): cover TaskTools 5 handlers + 5 specs`
   - `feat(s12): add TaskTools`
   - `test(s12): update AgentLoop + SystemPromptBuilder for 8 tools`
   - `feat(s12): wire 8 tools into AgentLoop and Main`
   - `chore(s12): simplify AgentLoop to remove s11 recovery paths`
   - `docs(s12): add implementation plan and Java README`

   That's too many. Let me condense to 5:

   1. `chore(s12): scaffold s12 package by copying minimal s11 base`
      — copies everything, strips AgentLoop recovery paths
   2. `feat(s12): add Task record and TaskStore`
      — production code, all tests committed together (the test files
        existed from the planning phase, and they pass)
   3. `test(s12): cover Task, TaskStore, TaskTools`
      — adds the test files (which were already RED, now GREEN)
   4. `feat(s12): wire 8 tools into AgentLoop and Main`
      — updates AgentLoop + Main + SystemPromptBuilder to add the 5 task tools
   5. `docs(s12): add implementation plan and Java README`

   Hmm but this has the order inverted. The TDD way is:
   - write tests (RED) → commit
   - write production (GREEN) → commit

   But our s11 plan above did it as:
   - feat: production code
   - test: tests

   which is the inverse but still readable because the test files are
   committed as their own diff. Let me just follow s11's pattern:
   feat (production) → test (RED-on-disk-but-passing-now) — it's fine
   because git history shows both the production code and the test
   coverage.

   Actually, looking at s11's actual commits:
   - 29a68d0 feat(s11): add RetryPolicy, RecoveryState, ReactiveCompact
   - 8e8505a test(s11): cover RecoveryState, RetryPolicy, ReactiveCompact

   The feat was committed first. The test was committed second. Both
   work because tests pass when both are on disk. The git history shows
   the logical progression. We'll do the same.

   Final commit plan (5):
   1. `chore(s12): scaffold s12 package by copying minimal s11 base` —
      includes AgentLoop simplification + pom.xml mainClass change
   2. `feat(s12): add Task record and TaskStore`
   3. `feat(s12): add TaskTools (5 handlers + 5 specs)`
   4. `feat(s12): wire 8 tools into AgentLoop, Main, and SystemPromptBuilder`
   5. `docs(s12): add implementation plan and Java README`

## Try-it prompts

1. `Create tasks: setup database schema, create API endpoints (depends on schema), write tests (depends on endpoints), write docs (depends on schema)`
2. `List all tasks and their statuses`
3. `Claim the first unblocked task and complete it`
4. `List tasks again — which ones are now unblocked?`

## Open questions

- Should the 5 new tools survive the s11-s12 transition as a *new*
  `TaskTools` class, or should we add them to the existing `Tools`
  class? Decision: `TaskTools` — separation of concerns. The `Tools`
  class stays focused on the file/shell operations.
- Should `TaskStore` use Jackson's record support (2.12+) or a custom
  serializer? Decision: Jackson records — already in our deps.
- How should `get_task` format the JSON for the model? Decision:
  pretty-printed (matches Python's `json.dumps(asdict(task), indent=2)`).
