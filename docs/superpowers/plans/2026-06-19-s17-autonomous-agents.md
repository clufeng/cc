# s17: Autonomous Agents — Java/Maven port

> Implements the **WORK → IDLE → SHUTDOWN teammate lifecycle**, **idle polling**,
> **automatic task claiming**, and **identity re-injection** from
> `learn-claude-code/s17_autonomous_agents/` in Java 17, Maven, and
> langchain4j 1.16.2. Adds 3 new teammate sub-tools (8 total sub-tools; Lead
> tool count unchanged at 17).

## Problem

In s16, teammates idle indefinitely after the model returns STOP (waiting for
inbox messages), but exit on `shutdown_request`. They don't look for new work
on their own — the Lead has to assign every task manually via `send_message`.
This doesn't scale: a Lead with a board of 10 unclaimed tasks would have to
spawn a teammate, then `send_message` 10 times to assign work, repeating per
teammate.

Real Claude Code teammates self-organize: when they finish work, they poll
their inbox and the task board. If there's an unclaimed task with all
dependencies completed, they auto-claim it. They exit only on a 60-second
idle timeout or a `shutdown_request`.

## Approach (matches Python teaching example exactly)

| Layer | What it does | Why |
|---|---|---|
| `AutonomousAgent` (new helper) | `idlePoll(name, history)` — sleeps 5s × 12 = 60s; checks inbox (dispatch shutdown_request, inject `<inbox>` for ordinary messages); checks `scanUnclaimedTasks` and auto-claims the first available task; returns `"work"`, `"shutdown"`, or `"timeout"`. | Single function that all 3 mechanisms roll up. The Python teaches the polling loop; we mirror it. |
| `TaskSystem.scanUnclaimedTasks()` | Find tasks where `status == pending`, `owner == null`, `canStart(id)` (all deps completed). | Auto-claim condition. |
| `TaskSystem.claimTask(taskId, owner)` | Reject if status ≠ `pending`, or owner already set, or deps not satisfied. Set owner + status=`in_progress`. | s17 needs the owner check that s15's simpler `claimTask` didn't have. |
| 3 new teammate sub-tools | `list_tasks`, `claim_task`, `complete_task`. Teammates can read the board, claim work, mark it complete — all from their own loop. | Reduces the Lead's coordination burden. |
| `TeammateRunner.run` outer loop | WORK (10 rounds max) → IDLE → repeat. After IDLE returns `"shutdown"` or `"timeout"`, the loop exits and the runner sends its final summary. | Teammate doesn't exit on first STOP. |
| Identity re-injection | If `history.size() <= 3` at the start of a new WORK phase, prepend `<identity>You are '<name>', role: <role>. Continue your work.</identity>`. | After autoCompact (s08) the conversation history shrinks to a summary; the model needs a fresh reminder of its role. |
| Lead `consumeInbox` (carried from s16) | Single unified inbox consumer that routes protocol responses via `ProtocolRegistry.matchResponse` and injects the rest as `[Inbox]`. The Python renamed the function `consume_lead_inbox`; we keep the s16 name `consumeInbox`. | Already in s16 — s17 just uses it from the main loop. |

### Threading model

```
REPL thread (Main)
   ↓ agentLock.lock()
AgentLoop.run(history)
   └─ drainScheduledJobs + injectBackgroundNotifications + consumeInbox
   └─ LLM call → tool dispatch → return

TeammateRunner.run(role, prompt)  ← spawned by Lead via spawn_teammate
   while !exit:
     identity-reinject if history shrank
     WORK phase (≤ 10 rounds):
        inbox read → dispatch protocol (shutdown_request → ack & break, plan_approval_response → inject)
        non-protocol → <inbox> injection
        LLM call (sub-tools: bash, read, write, send_message, submit_plan, list_tasks, claim_task, complete_task)
        if stop_reason != tool_use: break WORK
     if shutdown: break
     IDLE phase: idlePoll(name, history) → "work" | "shutdown" | "timeout"
        if "work": continue outer loop (history now has new <inbox> or <auto-claimed>)
        else: break outer loop
   bus.send(name, "lead", summary, type="result")
   registry.unregister(name)
```

### Why an outer WORK/IDLE loop (not interleaved)

s16's runner already had an idle loop after WORK. s17 just renames it `IDLE`
and adds the `scanUnclaimedTasks` step. The outer `while True` is needed
because a teammate may cycle WORK → IDLE → WORK many times before exiting.
Real CC uses the same lifecycle shape.

### Why identity re-injection in the WORK loop entry

After `autoCompact` (s08) trims the conversation, `history.size()` drops
sharply. We detect that and prepend a `<identity>` message so the model
remembers who it is. Real CC keeps the system prompt across compaction, so
this is a teaching-version workaround.

### Why 60s timeout instead of "long forever"

The teaching example uses a finite timeout so the REPL eventually exits
cleanly. Real CC has no fixed timeout — the Lead explicitly sends
`request_shutdown`. Java port matches Python's 60s budget.

## File map

### New files

| Path | Purpose |
|---|---|
| `src/main/java/com/hb/cc/s17/AutonomousAgent.java` | `idlePoll(name, history)` static helper + constants `IDLE_POLL_INTERVAL_SECONDS = 5`, `IDLE_TIMEOUT_SECONDS = 60`. |
| `src/test/java/com/hb/cc/s17/AutonomousAgentTest.java` | Tests for idlePoll's three return values + task auto-claim + shutdown in IDLE. |
| `docs/superpowers/plans/2026-06-19-s17-autonomous-agents.md` | This file. |
| `doc/s17_autonomous_agents/README.java.md` | Java-specific run guide. |

### Updated files

| Path | Change |
|---|---|
| `src/main/java/com/hb/cc/s17/TaskSystem.java` | + `scanUnclaimedTasks()`. `claimTask(id, owner)` now checks owner + deps (s15 had no owner check). `completeTask` returns unblocked tasks info (already partially in s12 — verify). |
| `src/main/java/com/hb/cc/s17/TeammateRunner.java` | Outer `while !exit` loop wrapping WORK (≤10 rounds) and IDLE. + 3 sub-tools (list_tasks, claim_task, complete_task). + identity re-injection at WORK entry. |
| `src/test/java/com/hb/cc/s17/TaskSystemTest.java` | + scanUnclaimedTests; refine claimTask tests for owner check. |
| `src/test/java/com/hb/cc/s17/TeammateRunnerTest.java` | + IDLE/WORK lifecycle tests; + sub-tools count 5→8. |
| `src/test/java/com/hb/cc/s17/TeamToolsTest.java` | Update Lead tool count to 17 (unchanged from s16). |
| `pom.xml` | mainClass → `com.hb.cc.s17.Main`. |

(All s16 → s17 carry-over via scaffold step; see "Scaffolding" below.)

## API contracts

### `TaskSystem.scanUnclaimedTasks()`

```java
public List<Task> scanUnclaimedTasks() {
    List<Task> unclaimed = new ArrayList<>();
    for (Path p : tasksDir.listFiles()) {
        if (!p.getFileName().toString().startsWith("task_")) continue;
        Task t = readTask(p);
        if (t.status().equals("pending") && t.owner() == null
                && canStart(t.id())) {
            unclaimed.add(t);
        }
    }
    return unclaimed;
}
```

`s15`'s `TaskSystem.claimTask(id)` already exists but doesn't check owner.
s17 updates `claimTask(id, owner)`:
- status must be `pending`
- owner must be null
- deps must all be `completed`

Each check returns a user-readable error string; success returns
`"Claimed <id> (<subject>)"` and saves the task with owner + status=`in_progress`.

### `AutonomousAgent.idlePoll(name, history)`

```java
public static String idlePoll(String name, List<ChatMessage> history,
                              MessageBus bus, TaskSystem taskSystem) {
    int iterations = IDLE_TIMEOUT_SECONDS / IDLE_POLL_INTERVAL_SECONDS;
    for (int i = 0; i < iterations; i++) {
        // 0 means "no sleep" for tests; production uses IDLE_POLL_INTERVAL_SECONDS
        if (IDLE_POLL_INTERVAL_SECONDS > 0) sleep(IDLE_POLL_INTERVAL_SECONDS);
        // Inbox check first
        List<Message> inbox = bus.readInbox(name);
        for (Message m : inbox) {
            if (Message.TYPE_SHUTDOWN_REQUEST.equals(m.type())) {
                String reqId = extractRequestId(m);
                bus.send(name, "lead", "Shutting down gracefully.",
                         Message.TYPE_SHUTDOWN_RESPONSE,
                         Map.of("request_id", reqId, "approve", true));
                return "shutdown";
            }
        }
        if (!inbox.isEmpty()) {
            // Non-protocol: inject <inbox>...</inbox> into history
            history.add(UserMessage.from(formatInbox(inbox)));
            return "work";
        }
        // Task board check
        List<Task> unclaimed = taskSystem.scanUnclaimedTasks();
        if (!unclaimed.isEmpty()) {
            Task task = unclaimed.get(0);
            String result = taskSystem.claimTask(task.id(), name);
            if (result.startsWith("Claimed")) {
                history.add(UserMessage.from(
                    "<auto-claimed>Task " + task.id() + ": "
                    + task.subject() + "</auto-claimed>"));
                return "work";
            }
        }
    }
    return "timeout";
}
```

For tests, `IDLE_POLL_INTERVAL_SECONDS = 0` (busy-poll) so they don't hang.
Production uses 5 (matching Python).

### `TeammateRunner.run(role, prompt)` — outer loop

```java
public String run(String role, String prompt) {
    List<ChatMessage> history = new ArrayList<>();
    history.add(UserMessage.from(prompt));
    List<ToolSpecification> subSpecs = subSpecifications();  // 8 specs
    Map<String, ToolHandler> subHandlers = subHandlers();    // 8 handlers

    boolean exit = false;
    String lastSummary = "Done.";

    try {
        while (!exit) {
            // Identity re-injection
            if (history.size() <= 3) {
                history.add(0, UserMessage.from(
                    "<identity>You are '" + name + "', role: " + role
                    + ". Continue your work.</identity>"));
            }

            // WORK phase: up to 10 rounds
            boolean shutdownDuringWork = false;
            int rounds = 0;
            while (rounds++ < MAX_ROUNDS && !shutdownDuringWork) {
                List<Message> inbox = bus.readInbox(name);
                List<Message> nonProtocol = new ArrayList<>();
                for (Message m : inbox) {
                    if (dispatchProtocol(name, m, history)) {
                        shutdownDuringWork = true;
                        break;
                    }
                    if (!isProtocol(m)) nonProtocol.add(m);
                }
                if (shutdownDuringWork) break;
                if (!nonProtocol.isEmpty()) {
                    history.add(UserMessage.from(formatInbox(nonProtocol)));
                }
                // ... LLM call + tool dispatch (same as s16)
                if (finishReason != TOOL_EXECUTION) break;
            }

            if (shutdownDuringWork) break;

            // IDLE phase
            String idleResult = AutonomousAgent.idlePoll(
                name, history, bus, taskSystem);
            if ("work".equals(idleResult)) continue;  // back to outer loop
            break;  // "shutdown" or "timeout"
        }
    } finally {
        finish(lastSummary);
    }
    return lastSummary;
}
```

### 3 new teammate sub-tools

| Name | Spec fields | Handler |
|---|---|---|
| `list_tasks` | (none) | `TaskSystem.listTasks()` formatted |
| `claim_task` | `task_id` (string) | `TaskSystem.claimTask(id, owner=name)` |
| `complete_task` | `task_id` (string) | `TaskSystem.completeTask(id)` |

Total sub-tools: **8** = `bash, read_file, write_file, send_message, submit_plan, list_tasks, claim_task, complete_task`.

Lead tools: **17** (unchanged from s16).

### Identity re-injection

A simple size check (`history.size() <= 3`) detects post-compaction state.
The `<identity>` block is prepended to `history` (not added at the end) so
the model sees it as the freshest context. This matches the Python exactly.

## Test plan

| File | New tests | Total |
|---|---|---|
| AutonomousAgentTest | 8 | 8 |
| TaskSystemTest (s17) | +4 (scanUnclaimed, claimTask owner check) | ~13 |
| TeammateRunnerTest (s17) | +4 (outer loop, IDLE return values, identity re-inject, 8 sub-tools count) | ~14 |
| TeamToolsTest (rename) | 0 | 8 |
| AgentLoopTest (carry) | 0 | 15 |
| MessageBusTest (carry) | 0 | 9 |
| ToolsTest (carry) | 0 | 11 |
| SystemPromptBuilderTest (carry) | 0 | 11 |
| **New tests in s17** | **16 new + 130 carried = 146** | |
| **Grand total** | | **~1466** |

(Estimate; final figures may shift by 1-2 tests.)

## Edge cases

1. **`scanUnclaimedTasks` with no tasks**: returns empty list, `idlePoll` returns `"timeout"`.
2. **`scanUnclaimedTasks` skips claimed tasks**: a task with `owner=alice` is never returned.
3. **`scanUnclaimedTasks` skips tasks with incomplete deps**: a task with `blockedBy=[task_a]` where `task_a` is `pending` is skipped.
4. **`scanUnclaimedTasks` returns tasks in file-name order**: matches Python's `sorted(TASKS_DIR.glob(...))`.
5. **`claimTask` rejects double-claim**: first call succeeds; second call returns `"Task <id> already owned by <name>"`.
6. **`claimTask` rejects non-pending**: returns `"Task <id> is <status>, cannot claim"`.
7. **`idlePoll` returns `"shutdown"` when shutdown_request arrives during IDLE** (no sleep interruption).
8. **`idlePoll` returns `"work"` when inbox has non-protocol messages**: injects `<inbox>` and returns.
9. **`idlePoll` returns `"work"` when unclaimed task exists**: auto-claims and injects `<auto-claimed>`.
10. **`idlePoll` returns `"timeout"` when both inbox and board are quiet for 60s**.
11. **Identity re-injection only when `history.size() <= 3`**: not on every iteration.
12. **Outer loop exits on `shutdown` and `timeout`**: returns to `finish(lastSummary)`.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `scan_unclaimed_tasks` | function | `TaskSystem.scanUnclaimedTasks()` |
| `idle_poll` | function | `AutonomousAgent.idlePoll` static |
| `claim_task` owner check | yes | yes |
| `complete_task` returns unblocked | yes | yes (carried from s12) |
| 3 teammate sub-tools | yes | yes |
| Identity re-injection | yes | yes |
| IDLE poll interval | 5s | 5s (configurable: 0 for tests) |
| IDLE timeout | 60s | 60s |
| Concurrency | GIL | Java threads |
| Real CC's `useTaskListWatcher` (fs.watch) | omitted | omitted (sleep-poll only) |
| Real CC's `idle_notification` | omitted | omitted (sleep-poll only) |
| Real CC's `proper-lockfile` file locks | omitted | omitted (owner check only) |

## Steps

1. Carry over all s16 source files to s17 package (s17/ → s16/ rename in package declarations and references).
2. Write `TaskSystem.scanUnclaimedTasks()` + update `claimTask(id, owner)` to add owner + dep checks.
3. Write `AutonomousAgent.idlePoll(name, history, bus, taskSystem)` with the 3-return-value protocol.
4. Refactor `TeammateRunner.run` to outer WORK/IDLE loop; add 3 sub-tools (list_tasks, claim_task, complete_task); add identity re-injection.
5. Update `Main` to construct `TaskSystem` with the same `tasksDir` (carried from s12/s15) and pass it to `TeammateRunner`.
6. Update tests: add `AutonomousAgentTest`, expand `TaskSystemTest`, expand `TeammateRunnerTest`, update tool counts.
7. Update `pom.xml` mainClass → `com.hb.cc.s17.Main`.
8. Run `mvn test` — must hit ~1466 tests passing.
9. Commit: docs(plan), feat, docs(README).

## Open questions

None — the Python teaches the contract clearly; the Java port is mechanical.

## Scaffolding

Copy all `com.hb.cc.s16` source and test files into a new `com.hb.cc.s17`
package with package declarations and references renamed. Steps:

```sh
cd /Users/clufeng/Code/cc
mkdir -p src/main/java/com/hb/cc/s17 src/test/java/com/hb/cc/s17
for f in src/main/java/com/hb/cc/s16/*.java; do
    base=$(basename "$f")
    sed 's/com\.hb\.cc\.s16/com.hb.cc.s17/g' "$f" > "src/main/java/com/hb/cc/s17/$base"
done
for f in src/test/java/com/hb/cc/s16/*.java; do
    base=$(basename "$f")
    sed 's/com\.hb\.cc\.s16/com.hb.cc.s17/g' "$f" > "src/test/java/com/hb/cc/s17/$base"
done
```

Update `pom.xml` mainClass to `com.hb.cc.s17.Main`. Verify with
`mvn -q test-compile` that all 1330 s16 tests still compile against the new
package — but we keep s16 unchanged in the source tree; only s17 is new.
