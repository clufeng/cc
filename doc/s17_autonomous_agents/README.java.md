# s17: Autonomous Agents (Java)

Java/Maven port of [`learn-claude-code/s17_autonomous_agents`](https://github.com/anthropics/learn-claude-code/tree/main/s17_autonomous_agents).
Gives teammates a **WORK → IDLE → SHUTDOWN** lifecycle: while idle,
they sleep-poll their inbox and the task board; if there's an
unclaimed task with all dependencies completed, they auto-claim it.

> **See also:** the [Python teaching example](../learn-claude-code/s17_autonomous_agents/code.py)
> this port is based on. This README documents only the Java/Maven-specific
> build, run, and design notes.

## What's new in s17

| Concept | Where | Behavior |
|---|---|---|
| `AutonomousAgent.idlePoll(name, history, bus, store, pollSec)` | `AutonomousAgent.java` | Sleep-polls for new work; returns `"work"`, `"shutdown"`, or `"timeout"`. |
| `TaskStore.scanUnclaimed()` | `TaskStore.java` | Returns pending + unowned + deps-completed tasks. |
| `TaskStore.claim(id, owner)` owner check | `TaskStore.java` | Rejects if `task.owner` is already set (defensive against auto-claim races). |
| Outer WORK/IDLE loop | `TeammateRunner.run` | Replaces the s16 inner WORK loop with an outer `while !exit` that cycles WORK → IDLE. |
| `identity` re-injection | `TeammateRunner.reinjectIdentityIfNeeded` | If `history.size() <= 3` at WORK entry, prepend `<identity>...</identity>`. |
| 3 new teammate sub-tools | `TeammateRunner.subSpecifications` | `list_tasks`, `claim_task`, `complete_task` → 8 sub-tools total. |
| `TaskTools.runListForTeammate` | `TaskTools.java` | Package-public helper so `TeammateRunner.subHandlers` can delegate to the same list formatting. |

**Lead tools: 17 (unchanged from s16).**
**Teammate sub-tools: 8** (was 5).

## Build

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected output: `Tests run: 1591, Failures: 0, Errors: 0, Skipped: 0`
(1330 carried from s16 + 261 net new from s17, including both the s16
and s17 packages running together).

## Run

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
mvn -q exec:java
```

```
s17: Autonomous Agents -- WORK/IDLE lifecycle + idle_poll + auto-claim
Task directory: <workdir>/.tasks
Scheduled jobs: <workdir>/.scheduled_tasks.json
Mailbox dir:    <workdir>/.mailboxes
Type a question and hit enter. Type q to quit.

s17 >> Create 3 tasks on the board, then spawn alice and bob. Watch them auto-claim and work.
```

## Lifecycle diagram

```
TeammateRunner.run(role, prompt)
   │
   ├─ outer while !exit
   │    │
   │    ├─ reinjectIdentityIfNeeded(history, role)   ← if history shrank to ≤ 3
   │    │
   │    ├─ runWorkPhase(...)                          ← up to 10 LLM rounds
   │    │    for round in 0..10:
   │    │       inbox = bus.readInbox(name)
   │    │       dispatch protocol messages
   │    │       call model with sub-tools (8)
   │    │       if finish != TOOL_EXECUTION: break
   │    │
   │    ├─ if shutdownDuringWork: break
   │    │
   │    └─ AutonomousAgent.idlePoll(name, history, bus, taskStore, 5)
   │         sleep 5s × 12 = 60s budget
   │         ① inbox? → shutdown | inject <inbox> → "work"
   │         ② scanUnclaimed? → claim → inject <auto-claimed> → "work"
   │         else → loop
   │         return "timeout" when budget exhausted
   │
   └─ finish(summary): bus.send(..., "result"), registry.unregister(name)
```

## Concurrency model

| Thread | Role | Notes |
|---|---|---|
| REPL (`Main.main`) | Reads user input, runs Lead agent turn under `agentLock` | Calls `consumeInbox` between user turns |
| Teammate thread | Runs one `TeammateRunner.run` in an outer WORK/IDLE loop | Daemon thread; exits on `shutdown_request` or 60s idle timeout |
| Cron scheduler | Own thread; ticks every 30s | Same as s14 |
| Cron queue processor | Own thread; tryLocks `agentLock` to deliver fired jobs | Same as s14 |

Within a teammate, the inner WORK loop is single-threaded. The
outer WORK/IDLE loop is also single-threaded per teammate. Multiple
teammates can race on the same unclaimed task; the `TaskStore.claim`
owner check prevents double-claim (real CC uses `proper-lockfile`).

## Auto-claim state machine

```
TaskStore.scanUnclaimed():
  for each task in list():
    if status != PENDING: skip
    if owner != null: skip
    if not canStart(id): skip     ← all deps must be COMPLETED
    add to result
  return result                  ← in file-name order

idlePoll:
  inbox read:
    shutdown_request → ack → return "shutdown"
    other → inject <inbox> → return "work"
    empty → fall through
  board scan:
    unclaimed[0] = task
    store.claim(task.id, name)   ← race-protected by owner check
    if "Claimed" → inject <auto-claimed> → return "work"
    else → continue loop
  return "timeout" after 60s
```

## Try-it prompts

1. **Auto-claim**: `Create 3 tasks on the board, then spawn alice and bob. Watch them auto-claim and work.`
2. **Dependency unblock**: `Create task A and task B with blockedBy=[A]. Spawn alice. Have her complete A. Bob should auto-claim B once A is done.`
3. **Idle timeout**: `Spawn a teammate with no tasks on the board. Watch it idle-poll for 60s and exit.`
4. **Shutdown in IDLE**: `Spawn alice. Wait 15s. Then send shutdown_request. She should exit immediately during the IDLE phase.`
5. **Identity re-injection**: `Compress alice's history aggressively (or fill her context), then trigger a new task. She should re-receive her identity message.`

## Design notes

1. **`AutonomousAgent.idlePoll` is a static method, not a class.**
   The state lives in `MessageBus`, `TaskStore`, and the caller's
   `history` list. There is no `AutonomousAgent` instance to construct.

2. **`pollIntervalSec` is a parameter, not a constant.** Production
   passes `5` (5 seconds, matching Python); tests pass `0` to
   busy-poll with a 3-iteration budget. This keeps tests fast while
   matching the real cadence at runtime.

3. **The outer WORK/IDLE loop is in `TeammateRunner.run`, not in
   `AutonomousAgent`.** `AutonomousAgent` is just the IDLE phase
   helper. The outer loop lives where the lifecycle belongs — on
   the runner that owns the teammate's history.

4. **Identity re-injection uses a size threshold (`<= 3`).** This
   matches the Python's `if len(messages) <= 3`. Real CC preserves
   the system prompt across compaction; the threshold is a teaching
   workaround. The `<identity>` block is prepended (not appended)
   so the model sees it as fresh context.

5. **Inner WORK loop is capped at 10 rounds.** Matches the
   Python's `for _ in range(10)`. Prevents a runaway model from
   looping forever inside WORK before the outer IDLE check.

6. **`TaskStore.claim` rejects double-claim explicitly via the
   `task.owner` check.** The status check would catch most cases
   (second claim sees IN_PROGRESS), but the explicit owner check
   makes the failure message more user-friendly and is defensive
   against race windows where status is PENDING but owner is set.

7. **`scanUnclaimed` returns tasks in file-name order.** Matches
   the Python's `sorted(TASKS_DIR.glob(...))`. With Java's
   `Files.list().sorted()`, this is consistent.

8. **Inbox-first, board-second.** A `shutdown_request` during IDLE
   always wins over an unclaimed task. Real CC uses the same
   priority order.

9. **No file locking.** Real CC uses `proper-lockfile` for
   task-file locks (per-task) and task-list locks (atomic claim).
   The Java port uses the owner check only; concurrent
   teammates racing on the same task may both see it as
   unclaimed but only one will succeed in setting owner.

10. **`TaskTools.runListForTeammate` is a package-public delegation
    method.** The teammate's `list_tasks` handler doesn't reimplement
    the formatting — it calls the same `runList` the Lead uses.

11. **`bus.readInbox(name)` is destructive.** The runner reads at
    the top of each WORK iteration AND at the start of each IDLE
    iteration. A shutdown_request sent during a model call is
    picked up on the NEXT iteration's read.

12. **The 8-arg `TeammateRunner` constructor is the canonical one.**
    The 5-/6-/7-arg constructors delegate with sensible defaults
    (`ProtocolRegistry = new`, `TaskStore = new TaskStore(workdir)`,
    `idlePollSeconds = 1`). Tests use the 7-arg form with
    `idlePollSeconds = 0` for fast iteration.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `scan_unclaimed_tasks` | function | `TaskStore.scanUnclaimed()` |
| `idle_poll` | function | `AutonomousAgent.idlePoll(...)` static |
| `claim_task` owner check | yes | yes |
| 3 teammate sub-tools | yes | yes |
| Identity re-injection | yes | yes |
| WORK → IDLE outer loop | yes | yes |
| IDLE poll interval | 5s | 5s (configurable: 0 for tests) |
| IDLE timeout | 60s | 60s |
| Concurrency | GIL | Java threads |
| Real CC's `useTaskListWatcher` (fs.watch) | omitted | omitted (sleep-poll only) |
| Real CC's `idle_notification` | omitted | omitted (sleep-poll only) |
| Real CC's `proper-lockfile` | omitted | omitted (owner check only) |
| Real CC's `tryClaimNextTask` | omitted | omitted (auto-claim is in `idle_poll`) |
| Real CC's `findAvailableTask` | folded into `scanUnclaimed` | folded into `scanUnclaimed` |

## Test summary

| File | New tests | Total in s17 |
|---|---|---|
| AutonomousAgentTest | 8 | 8 |
| TaskStoreScanUnclaimedTest | 9 | 9 |
| TeammateRunnerTest | +10 | 20 |
| TaskStoreTest | 0 (owner check) | 19 |
| TaskToolsTest | 0 (runListForTeammate) | 13 |
| TeamToolsTest | 0 | 8 |
| AgentLoopTest | 0 | 15 |
| MessageBusTest | 0 | 9 |
| ToolsTest | 0 | 11 |
| SystemPromptBuilderTest | 0 | 11 |
| ProtocolStateTest | 0 | 4 |
| ProtocolRegistryTest | 0 | 14 |
| ProtocolToolsTest | 0 | 11 |
| (s12-s15 carry-over) | | 130 |
| **New tests in s17** | **27 new** | |
| **Carried from s16** | | 173 |
| **Total in s17 package** | | **261** |
| **Grand total (all stations)** | | **1591** |

(Test counts include both s16 and s17 packages — both compile and run.)
