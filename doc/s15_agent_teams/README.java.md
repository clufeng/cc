# s15: Agent Teams -- Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`.
s15 adds **multi-agent coordination**: a file-based `MessageBus` for
asynchronous communication, a `TeammateRunner` that runs a teammate
in its own thread with a simplified 4-tool sub-agent, and a
`TeammateRegistry` that tracks active teammates by name. The Lead
agent can spawn teammates via `spawn_teammate`, send messages via
`send_message`, and read its own inbox via `check_inbox`.

The teaching example carries s14's 11 tools forward and adds 3
team tools (spawn_teammate, send_message, check_inbox) for a total
of **14 tools**. No new dependencies -- the bus is a JSONL file
per agent; the registry is a `ConcurrentHashMap`.

Package: `com.hb.cc.s15`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s15.Main
src/main/java/com/hb/cc/s15/
  ├── Main.java                   # Updated: bus + registry + 3 team tools + drainInbox between turns
  ├── AgentLoop.java              # Updated: 10-arg ctor; public drainInbox(history)
  ├── Message.java                # NEW -- record {from, to, content, type, ts}
  ├── MessageBus.java             # NEW -- file-based mailboxes (.mailboxes/*.jsonl)
  ├── TeammateRegistry.java       # NEW -- ConcurrentHashMap-backed active teammates
  ├── TeammateRunner.java         # NEW -- 10-round sub-agent with 4 tools
  ├── TeamTools.java              # NEW -- 3 spec + 3 handler static methods
  ├── Tools.java                  # (carried) cron specs unchanged
  ├── Task.java                   # (carried from s14)
  ├── TaskStore.java              # (carried from s14)
  ├── TaskTools.java              # (carried from s14)
  ├── SystemPromptBuilder.java    # (carried) tools list now 14
  ├── PathSafety.java             # (carried)
  ├── ToolHandler.java            # (carried)
  ├── StreamingPrinter.java       # (carried)
  ├── BackgroundTask.java         # (carried)
  ├── BackgroundTasks.java        # (carried)
  ├── CronJob.java                # (carried)
  ├── CronFieldMatcher.java       # (carried)
  ├── CronExpr.java               # (carried)
  ├── CronScheduler.java          # (carried)
  └── CronQueueProcessor.java     # (carried)
src/test/java/com/hb/cc/s15/
  ├── MessageBusTest.java         # 7 tests
  ├── TeammateRegistryTest.java   # 7 tests
  ├── TeammateRunnerTest.java     # 5 tests
  ├── TeamToolsTest.java          # 8 tests
  ├── AgentLoopTest.java          # 12 tests -- 9 carried + 3 inbox-drain
  ├── ToolsTest.java              # 11 tests -- 10 carried + 1 (14-tool name list)
  ├── SystemPromptBuilderTest.java # 11 tests -- 10 carried + 1 (14-tool cache)
  ├── BackgroundTaskTest.java     # 4 (carried)
  ├── BackgroundTasksTest.java    # 14 (carried)
  ├── ShouldRunBackgroundTest.java # 16 (carried)
  ├── CronJobTest.java            # 4 (carried)
  ├── CronFieldMatcherTest.java   # 14 (carried)
  ├── CronExprTest.java           # 14 (carried)
  ├── CronSchedulerTest.java      # 20 (carried)
  ├── CronQueueProcessorTest.java # 4 (carried)
  ├── TaskTest.java               # 8 (carried)
  ├── TaskStoreTest.java          # 19 (carried)
  ├── TaskToolsTest.java          # 13 (carried)
  └── PathSafetyTest.java         # 4 (carried)
docs/superpowers/plans/2026-06-19-s15-agent-teams.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s15.*`) |
|---|---|
| `MessageBus` class | `MessageBus` + `Message` (Java record, immutable) |
| `.mailboxes/<name>.jsonl` (one line per msg) | Same on disk; `send()` appends a JSON line, `readInbox()` reads + deletes |
| `MessageBus.send(from, to, content, type)` | `MessageBus.send(from, to, content, type)` |
| `MessageBus.read_inbox(agent)` | `MessageBus.readInbox(agent)` (returns `List<Message>`, destructive) |
| `active_teammates: dict[str, bool]` | `TeammateRegistry.active` (`ConcurrentHashMap<String, Thread>`) |
| `spawn_teammate_thread(name, role, prompt)` | `TeamTools.handlers(...).get("spawn_teammate")` builds a `TeammateRunner`, wraps in `Thread.start()` |
| `def run()` (sub-loop body, max 10 rounds) | `TeammateRunner.run(role, prompt)` |
| sub-tools list `[bash, read_file, write_file, send_message]` | `TeammateRunner.subSpecifications()` (4 specs) |
| sub-handlers map | `TeammateRunner.subHandlers()` (4 handlers; send_message captures `name` for `from` field) |
| `BUS.send(name, "lead", summary, "result")` (final summary) | `TeammateRunner.finish(summary)` calls `bus.send(name, "lead", summary, Message.TYPE_RESULT)` |
| `active_teammates.pop(name, None)` | `TeammateRegistry.unregister(name)` |
| `BUS.read_inbox(name)` (teammate reads its inbox between rounds) | `MessageBus.readInbox(name)` at top of each round |
| 3 Lead tools | `TeamTools.specifications()` + `TeamTools.handlers(model, workdir, bus, registry, leadName)` |
| Inbox drain `BUS.read_inbox("lead")` between user turns | `AgentLoop.drainInbox(history)` (public; called by `Main` between turns) |

---

## The 14 tools

| Tool | Description |
|---|---|
| `bash` | (carried) with `run_in_background` parameter |
| `read_file` | (carried) |
| `write_file` | (carried) |
| `create_task` / `list_tasks` / `get_task` / `claim_task` / `complete_task` | (carried) 5 task tools |
| `schedule_cron` / `list_crons` / `cancel_cron` | (carried) 3 cron tools |
| `spawn_teammate` | **NEW**: spawn a teammate in a daemon thread (name, role, prompt) |
| `send_message` | **NEW**: write a message to a teammate's mailbox (to, content) |
| `check_inbox` | **NEW**: read the Lead's inbox, return formatted list |

The 3 team tool specs are in `TeamTools.specifications()` and their
handlers in `TeamTools.handlers(model, workdir, bus, registry, leadName)`.
The agent loop is constructed with the merged spec + handler maps
from all four sources (file/shell + task + cron + team) for 14
tools total.

---

## The 4 layers

```
                ┌───────────────────────┐
                │   Lead (AgentLoop)    │ stream chat, tool dispatch, drainScheduledJobs
                │   runs in REPL thread │ + drainInbox (between user turns)
                └───────────┬───────────┘
                            │ spawn_teammate (tool call)
                            ▼
                ┌───────────────────────┐
                │   TeammateRunner.run  │ 10-round sub-loop
                │   daemon thread       │ 4 tools (bash, read, write, send_message)
                └───────────┬───────────┘
                            │ bus.send (final summary, type="result")
                            ▼
                ┌───────────────────────┐
                │     MessageBus        │ file-based JSONL mailbox
                │ .mailboxes/<name>.    │ per agent
                │         jsonl         │  ReentrantLock (single-process safe)
                └───────────┬───────────┘
                            │ readInbox("lead") (destructive)
                            ▼
                ┌───────────────────────┐
                │   AgentLoop.          │ drains between user turns
                │   drainInbox(history) │ appends [Inbox] user message
                └───────────────────────┘
```

### 1. Lead (agent loop + REPL)

The Lead's `AgentLoop` is unchanged from s14 in shape but gains a
10-arg constructor (was 8) with `MessageBus bus` and `String leadName`.
The loop itself does not call `drainInbox` -- that runs **between**
user turns in `Main` (see layer 4 below).

### 2. Teammate (sub-agent)

`TeammateRunner` is a self-contained sub-agent. Each teammate has:
- its own `List<ChatMessage> history` (separate from the Lead's)
- its own `SystemMessage` system prompt: `"You are 'name', a role. Use tools to complete tasks. Send results via send_message to 'lead'."`
- 4 sub-tools (bash, read_file, write_file, send_message)
- 4 sub-handlers (the first 3 reuse `Tools.runBash/Read/Write`; the 4th captures `name` and calls `bus.send`)
- a round cap (default 10, configurable via constructor for tests)

The runner reads its own inbox at the top of every round
(`bus.readInbox(name)`) and injects any messages as a
`<inbox>...</inbox>` user message. This is how the Lead can
"interrupt" a teammate with a new instruction mid-task.

When the loop exits -- either because the model returned STOP or
because the round cap was hit -- the runner:
1. Extracts the last assistant text (or "Done." if none) as the summary.
2. Calls `bus.send(name, "lead", summary, Message.TYPE_RESULT)`.
3. Calls `registry.unregister(name)`.

### 3. MessageBus (file-based)

`<workdir>/.mailboxes/<agent>.jsonl`, one JSON object per line.
`send()` appends a single line; `readInbox()` reads all lines and
deletes the file. The destructive read pattern is the same as the
Python teaching example ("if two threads read the same inbox at
the same time, one of them might delete the file before the other
reads it").

The Java port adds a per-bus `ReentrantLock` around both `send` and
`readInbox` so the single-process case is race-free. Cross-process
races still exist (and are an explicit teaching simplification).

### 4. Lead inbox drain (between user turns)

`AgentLoop.drainInbox(history)` is **public** and called by
`Main` between user turns (NOT inside the `while(true)` loop).
Format:
```
[Inbox]
  [alice] I made the file
  [bob] I wrote the test
```

Why outside the loop? A teammate's summary should not interrupt
a tool dispatch in progress. Draining between turns keeps each
turn's tool execution clean: the model sees the inbox summary as
a single user message and can decide what to do with it.

`drainInbox` is idempotent: a second call with an empty inbox is
a no-op (no message added to history).

---

## Concurrency model

Three independent sources of asynchronous work:
1. **REPL thread** -- user input → agent.run() → reply
2. **Cron queue processor** (s14) -- tryLock(agentLock), fires cron jobs
3. **Teammate threads** -- spawned by Lead via spawn_teammate, write to bus

The Lead's `agentLock` still serializes:
- REPL (holds lock for duration of turn)
- Cron queue processor (tryLock, skips if REPL is busy)

Teammates do NOT take the `agentLock`. They run in their own
daemon threads, write to the bus, and the Lead reads the bus
between turns. This is a key design point: a teammate that
takes 30 seconds doesn't block the Lead or the REPL.

```
Thread        Operation                          Lock
─────────────────────────────────────────────────────────────
REPL          user prompt → agent.run()          holds agentLock
Cron processor queue has work → tryLock           skip if held
Teammate      model call + tool dispatch          no lock
              (parallel to REPL)
Bus write     append .jsonl line                 bus.lock (internal)
Bus read      read all lines + delete            bus.lock (internal)
```

---

## spawn_teammate handler details

```java
map.put(SPAWN, args -> {
    String name = asString(args, "name");
    String role = asString(args, "role");
    String prompt = asString(args, "prompt");
    if (name == null || name.isBlank()) return "Error: 'name' is required";
    if (role == null || role.isBlank()) return "Error: 'role' is required";
    if (prompt == null || prompt.isBlank()) return "Error: 'prompt' is required";
    synchronized (registry) {
        if (registry.isActive(name)) {
            return "Error: Teammate '" + name + "' already exists";
        }
        Thread realThread = new Thread(
            () -> new TeammateRunner(model, workdir, bus, registry, name)
                    .run(role, prompt),
            "teammate-" + name);
        realThread.setDaemon(true);
        registry.register(name, realThread);
        realThread.start();
    }
    return "Teammate '" + name + "' spawned as " + role;
});
```

Key points:
- The check-then-act on the registry is `synchronized` so two
  concurrent spawns of the same name can't both pass the check.
- The `Thread` is started AFTER the registry entry is in place,
  so the runner can find its own name when it reads the registry.
- The thread is `daemon(true)` -- the JVM doesn't wait for it on
  exit (matching the Python's `daemon=True`).
- The runner's `run()` calls `registry.unregister(name)` when done,
  so the registry reflects current active state automatically.

---

## send_message handler

```java
map.put(SEND, args -> {
    String to = asString(args, "to");
    String content = asString(args, "content");
    if (to == null || to.isBlank()) return "Error: 'to' is required";
    if (content == null) content = "";
    bus.send(leadName, to, content);  // from field is "lead"
    return "Sent to " + to;
});
```

For the Lead, `from` is always `"lead"`. For teammates, the
`send_message` handler inside `TeammateRunner` uses the teammate's
name as `from`:
```java
map.put("send_message", args -> {
    String to = asString(args, "to");
    String content = asString(args, "content");
    bus.send(name, to, content);  // from field is the teammate's name
    return "Sent to " + to;
});
```

## check_inbox handler

```java
map.put(CHECK, args -> {
    List<Message> inbox = bus.readInbox(leadName);
    if (inbox.isEmpty()) return "(inbox empty)";
    StringBuilder sb = new StringBuilder();
    for (Message m : inbox) {
        String preview = m.content();
        if (preview.length() > INBOX_PREVIEW_CHARS) {
            preview = preview.substring(0, INBOX_PREVIEW_CHARS) + "...";
        }
        sb.append("  [").append(m.from()).append("] ")
                .append(preview).append("\n");
    }
    return sb.toString().stripTrailing();
});
```

Note: this is the **Lead's** check_inbox (Lead calls it as a tool).
Teammates don't have a check_inbox tool -- they read their own
inbox automatically at the top of every round (inside the runner's
loop), without needing an explicit tool call.

---

## File format

Mailboxes: `<workdir>/.mailboxes/<name>.jsonl`. One JSON object per line:
```json
{"from":"alice","to":"lead","content":"I made the file","type":"result","ts":1749876543.21}
```

For comparison:
- Task system (s12): `<workdir>/.tasks/<id>.json`, one file per task
- Cron system (s14): `<workdir>/.scheduled_tasks.json`, one list
- Team mailboxes (s15): `<workdir>/.mailboxes/<name>.jsonl`, append-only

---

## State machine

```
                       ┌─ spawn_teammate ─→  Thread.start
                       │                     registry.register(name, thread)
                       │
   Lead (REPL)         │
   (one user turn)     │   run agent loop
                       │     ├─ model call (TOOL_EXECUTION)
                       │     │   ├─ execute tools
                       │     │   └─ continue / STOP
                       │     └─ return AiMessage
                       │
                       │   after turn:
                       │     drainInbox(history)
                       │       readInbox(lead) -> [Inbox] user message
                       │
                       └─ (next turn reads the new [Inbox])

  Teammate thread (parallel, owns its own lock-free state)
    for round in 0..maxRounds:
       bus.readInbox(name)         # if non-empty, inject <inbox>...</inbox>
       model call (sub-tools)      # 4 tools only
         ├─ TOOL_EXECUTION: dispatch, add results
         └─ STOP: break
    bus.send(name, "lead", summary, "result")
    registry.unregister(name)
```

---

## What's preserved from s14

- 11 tools (3 file/shell + 5 task + 3 cron). 3 new team tools.
- Cron scheduler + queue + queue-processor (daemon-thread dispatch).
- Streaming chat pipeline (`StreamingPrinter` + `SystemPromptBuilder`).
- Section-based prompt assembly (4 sections: identity, tools, workspace, memory).
- Cache-on-unchanged-context pattern for system prompt.
- `PathSafety` rejects paths escaping the workdir.
- `TaskStore` (file-persisted task graph) and `TaskTools` (5 handlers).
- `BackgroundTasks` (daemon-thread dispatch with `<task_notification>`).
- `AgentLoop.run` is still a basic streaming + tool-dispatch loop.
- `ReentrantLock agentLock` for REPL vs queue-processor serialization.

## What's new in s15

- **`Message`** -- Java record (immutable) with `from`, `to`,
  `content`, `type`, `ts` (Unix seconds).
- **`MessageBus`** -- file-based mailboxes (`<workdir>/.mailboxes/*.jsonl`).
  `send()` appends a JSON line; `readInbox()` reads + deletes (consume-once).
- **`TeammateRegistry`** -- `ConcurrentHashMap<String, Thread>` of
  active teammates. `isActive` / `register` / `unregister` /
  `activeNames` (defensive copy).
- **`TeammateRunner`** -- 10-round sub-agent loop. Owns its own
  `history`, system prompt, and 4-tool spec/handler set. Reads its
  own inbox at the top of every round. Sends a final summary to
  Lead via the bus when done. Unregisters from the registry.
- **`TeamTools`** -- 3 new tool specs + 3 handlers
  (`spawn_teammate`, `send_message`, `check_inbox`).
- **`AgentLoop`** -- 10-arg constructor (gains `MessageBus`,
  `String leadName`). Public `drainInbox(history)` method for
  Main to call between user turns.
- **`Main`** -- builds `MessageBus` + `TeammateRegistry`, wires
  TeamTools into the merged spec/handler map, calls `drainInbox`
  between turns. Prompt updated to "s15: Agent Teams".

## What's dropped (per the teaching example)

- **15 message types** (real CC has plain text, idle_notification,
  permission_request, permission_response, plan_approval_request,
  plan_approval_response, shutdown_request, shutdown_approved,
  shutdown_rejected, task_assignment, team_permission_update,
  mode_set_request, sandbox_permission_*, teammate_terminated).
  Teaching uses two: `message` and `result` (the latter for the
  teammate's final summary).
- **Permission bubbling** (real CC's `permissionSync.ts` routes
  teammate permission requests to Lead for approval; the teaching
  example omits this entirely).
- **Teammate idle loop** (real CC uses an `idle_notification` flow
  where teammates wait for inbox messages between turns; the
  teaching example caps each teammate at 10 rounds and then exits).
- **`<teammate-message>` XML wrapping** (real CC wraps text
  messages in `<teammate-message>` for the model; the teaching
  example just writes the raw content into `[Inbox]` formatted text).
- **Shutdown handshake** -- that's s16.
- **Worktree isolation per teammate** -- that's s18.
- **Team config file** (real CC has `~/.claude/teams/<team>/config.json`).
- **Lead name as a tmux pane** (real CC spawns a tmux window per
  teammate; the teaching example uses a `Thread`).

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s15.Main)
```

You'll see the banner:
```
s15: Agent Teams -- MessageBus + spawn_teammate_thread + inbox injection
Task directory: /path/to/your/workdir/.tasks
Scheduled jobs: /path/to/your/workdir/.scheduled_tasks.json
Mailbox dir:    /path/to/your/workdir/.mailboxes
Type a question and hit enter. Type q to quit.
```

## Try it

1. `Spawn alice as a backend developer. Ask her to create a file called schema.sql with a users table.`
   → The model should call `spawn_teammate("alice", "backend developer", "create schema.sql ...")`.
   Watch for:
   - `[teammate] alice spawned as backend developer` (Lead's log)
   - `> bash` / `> write_file` (alice's sub-loop, purple)
   - `[teammate] alice finished` (alice's sub-loop end)
   - `> send_message` (alice sends the final summary)

2. Wait a few seconds. On your next turn:
   - `[inject inbox] 1 message(s) from alice` (purple)
   - `[Inbox]` user message in history with alice's summary

3. `Spawn bob as a tester. Ask him to read schema.sql and report what's in it.`
   → Both alice and bob (if you spawn both at once) run in parallel.

4. `Check your inbox.`
   → The model calls `check_inbox` and sees any unread summaries.

5. **Watch the colors**:
   - `> spawn_teammate` (yellow) -- tool invocation
   - `[teammate] alice spawned ...` (Lead's log)
   - alice's sub-loop: `> bash` / `> write_file` (each in their own thread, purple)
   - `[inject inbox] 1 message(s) from alice` (Lead's REPL)

6. **Check the mailboxes**:
   ```sh
   ls .mailboxes/
   cat .mailboxes/lead.jsonl      # messages TO Lead (after Lead has read them, this is empty)
   ```

---

## Design notes

- **File-based, not in-memory**: real CC also uses files
  (`~/.claude/teams/<team>/inboxes/<name>.json`). The teaching
  example uses JSONL (one object per line) for simpler append
  semantics. Real CC uses proper-lockfile for cross-process
  safety; the teaching example uses an in-process `ReentrantLock`
  and acknowledges the cross-process race.

- **Destructive read** (`read + unlink`): the same trade-off as
  the Python. The Java port adds a per-bus `ReentrantLock` to
  make the single-process case race-free. The "if you read your
  inbox at the same time as a teammate sends to it, you might
  miss a message" edge case is still possible but acceptable for
  a teaching example.

- **Sub-agent as a self-contained `TeammateRunner`**: we could
  have reused `AgentLoop` with a reduced spec/handler set, but
  the `AgentLoop` constructor is heavily coupled to
  `CronScheduler` / `BackgroundTasks` / `ReentrantLock` -- making
  the constructor parameters meaningful only for the Lead.
  A self-contained `TeammateRunner` with its own (private) loop
  is simpler, easier to test (no need to mock cron / backgrounds),
  and matches the Python structure.

- **`drainInbox` is between user turns, not inside the loop**:
  matches the Python's "教学版在用户输入循环外注入". The reason:
  a teammate's summary should not interrupt a tool dispatch in
  progress; it should land cleanly between turns. Doing it
  inside the loop would mean a teammate sending a message at
  the wrong moment could cause the Lead to abandon a half-done
  tool call.

- **`synchronized (registry)` in `spawn_teammate`**: the
  check-then-act (`isActive` then `register`) needs to be atomic
  so two concurrent spawns of the same name can't both pass the
  check. We synchronize on the registry object itself; the
  registry's `ConcurrentHashMap` doesn't help here because we
  need a two-step atomic check + write.

- **Real CC has 15 message types**: the teaching example collapses
  them to two (`message` for general comms, `result` for the
  teammate's final summary). Real CC has `idle_notification`,
  `permission_request/response`, `shutdown_request/approved/rejected`,
  `task_assignment`, etc. Adding them is a 1-message-type-at-a-time
  refactor; for the teaching example, the two types are enough to
  demonstrate the bus mechanism.

- **No permission bubbling**: the teaching example's `bash`,
  `read_file`, `write_file` tools have no permission checks at
  all (Lead's tools also don't, for that matter -- that's been
  the case since s02). Real CC's teammate permission flow is
  much more complex; the teaching example defers it entirely.

- **`Thread.start()` after `registry.register()`**: the runner
  can find its own name in the registry when it starts (it
  doesn't need to, but it could, for diagnostics). More
  importantly, the registry reflects the active set immediately,
  so a second `spawn_teammate("alice", ...)` would correctly
  fail with "already exists".

- **One mailbox file per agent**: matches the Python and matches
  real CC (`~/.claude/teams/<team>/inboxes/<name>.json`). The
  append-only format means concurrent sends are safe (each
  append is one line); concurrent reads race with each other and
  with sends, but that's the documented trade-off.

---

## Test summary

| Class | Tests | Notes |
|---|---|---|
| `MessageBusTest` | 7 | send/read, multi-msg, destructive read, unknown agent, multi-agent, default type, hasMailbox |
| `TeammateRegistryTest` | 7 | empty, unknown, register, unregister, unknown-unregister, defensive-copy, register-twice |
| `TeammateRunnerTest` | 5 | single-shot summary, max-rounds limit, unregister, tool dispatch + continue, reads inbox between rounds |
| `TeamToolsTest` | 8 | 3 specs + 3 handlers + 14-tool count |
| `AgentLoopTest` | 12 | 9 carried + 3 inbox-drain (drain injects, no extra msg, second call noop) |
| `ToolsTest` | 11 | 10 carried + 1 (14-tool name list) |
| `SystemPromptBuilderTest` | 11 | 10 carried + 1 (14-tool cache) |
| `BackgroundTaskTest` | 4 | (carried) |
| `BackgroundTasksTest` | 14 | (carried) |
| `ShouldRunBackgroundTest` | 16 | (carried) |
| `CronJobTest` | 4 | (carried) |
| `CronFieldMatcherTest` | 14 | (carried) |
| `CronExprTest` | 14 | (carried) |
| `CronSchedulerTest` | 20 | (carried) |
| `CronQueueProcessorTest` | 4 | (carried) |
| `TaskTest` | 8 | (carried) |
| `TaskStoreTest` | 19 | (carried) |
| `TaskToolsTest` | 13 | (carried) |
| `PathSafetyTest` | 4 | (carried) |
| **s15 total** | **195** | (30 new + 165 carried) |

Plus regression for s02..s14: 901 tests. **Grand total: 1096 tests, 0 failures.**

The 3 new `AgentLoopTest` cases use a real `MessageBus` (in a
`@TempDir`) and verify the drainInbox behavior:
- messages in Lead's inbox → `[Inbox]` user message appended, mailbox deleted
- no inbox → no extra message
- second call → noop (idempotent)
