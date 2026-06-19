# s14: Cron Scheduler -- Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`.
s14 adds **time-triggered work**: an independent scheduler daemon
thread polls the clock, fires matching cron jobs into a thread-safe
queue, and a queue-processor daemon wakes the agent when work is
queued and the agent is idle. Fired jobs arrive in the next user
message as `[Scheduled] {prompt}`.

The teaching example carries s13's 8 tools forward and adds 3 cron
tools (schedule_cron, list_crons, cancel_cron) for a total of 11.
No new dependencies -- the scheduler is a `Thread` + `ReentrantLock`,
persistence is Jackson + a JSON file.

Package: `com.hb.cc.s14`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s14.Main
src/main/java/com/hb/cc/s14/
  ├── Main.java                   # Updated: scheduler + queue-processor + agentLock
  ├── AgentLoop.java              # Updated: 8-arg ctor; drainScheduledJobs at iter start
  ├── CronJob.java                # NEW -- record {id, cron, prompt, recurring, durable}
  ├── CronFieldMatcher.java       # NEW -- single-field matching primitive
  ├── CronExpr.java               # NEW -- 5-field parsed expression with matches(dt)
  ├── CronScheduler.java          # NEW -- daemon thread, queue, durable JSON
  ├── CronQueueProcessor.java     # NEW -- daemon thread, idle lock gating
  ├── Tools.java                  # Updated: cronSpecifications() + cronHandlers(scheduler)
  ├── Task.java                   # (carried from s13)
  ├── TaskStore.java              # (carried from s13)
  ├── TaskTools.java              # (carried from s13) -- 5 task tools unchanged
  ├── SystemPromptBuilder.java    # (carried from s13) -- tools list now 11
  ├── PathSafety.java             # (carried from s13)
  ├── ToolHandler.java            # (carried from s13)
  ├── StreamingPrinter.java       # (carried from s13)
  ├── BackgroundTask.java         # (carried from s13)
  └── BackgroundTasks.java        # (carried from s13)
src/test/java/com/hb/cc/s14/
  ├── CronJobTest.java            # 4 tests
  ├── CronFieldMatcherTest.java   # 14 tests
  ├── CronExprTest.java           # 14 tests
  ├── CronSchedulerTest.java      # 20 tests
  ├── CronQueueProcessorTest.java # 4 tests
  ├── AgentLoopTest.java          # 9 tests -- 4 carried + 5 cron-drain
  ├── ToolsTest.java              # 11 tests -- 8 carried + 3 cron specs
  ├── SystemPromptBuilderTest.java # 11 tests -- 10 carried + 1 (11 tools)
  ├── BackgroundTaskTest.java     # 4 (carried)
  ├── BackgroundTasksTest.java    # 14 (carried)
  ├── ShouldRunBackgroundTest.java # 16 (carried)
  ├── TaskTest.java               # 8 (carried)
  ├── TaskStoreTest.java          # 19 (carried)
  ├── TaskToolsTest.java          # 13 (carried)
  └── PathSafetyTest.java         # 4 (carried)
docs/superpowers/plans/2026-06-19-s14-cron-scheduler.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s14.*`) |
|---|---|
| `@dataclass CronJob` | `CronJob` (Java record, immutable) |
| `_cron_field_matches(field, value)` | `CronFieldMatcher.matches(field, value, lo, hi)` |
| `cron_matches(expr, dt)` | `CronExpr.parse(expr).matches(dt)` |
| `validate_cron(expr)` | `CronExpr.parse(expr)` (throws on invalid) |
| `scheduled_jobs: dict[str, CronJob]` | `CronScheduler.jobs` (LinkedHashMap, ReentrantLock) |
| `cron_queue: list[CronJob]` | `CronScheduler.queue` (ArrayList, ReentrantLock) |
| `_last_fired: dict[str, str]` | `CronScheduler.lastFired` (LinkedHashMap) |
| `cron_scheduler_loop()` | `CronScheduler.run()` -- daemon thread, polls 1s |
| `consume_cron_queue() -> list[CronJob]` | `CronScheduler.drainQueue() -> List<CronJob>` |
| `has_cron_queue() -> bool` | `CronScheduler.hasWork() -> boolean` |
| `schedule_job(...)` | `CronScheduler.schedule(cron, prompt, recurring, durable)` |
| `cancel_job(id)` | `CronScheduler.cancel(id)` |
| `save_durable_jobs() / load_durable_jobs()` | `CronScheduler.saveDurable / loadDurable` (private) |
| `agent_lock` | `ReentrantLock agentLock` (caller-managed) |
| `queue_processor_loop()` | `CronQueueProcessor.run()` -- daemon thread, polls 200ms |
| `run_agent_turn_locked()` | `agent.run(history)` inside `agentLock.lock()/unlock()` |
| 3 cron tools | `Tools.cronSpecifications() + Tools.cronHandlers(scheduler)` |
| Agent-loop drain | `AgentLoop.drainScheduledJobs(history)` |

---

## The 11 tools

| Tool | Description |
|---|---|
| `bash` | (carried) with `run_in_background` parameter |
| `read_file` | (carried) |
| `write_file` | (carried) |
| `create_task` / `list_tasks` / `get_task` / `claim_task` / `complete_task` | (carried) 5 task tools |
| `schedule_cron` | **NEW**: register a cron job (cron, prompt, recurring, durable) |
| `list_crons` | **NEW**: list all registered jobs |
| `cancel_cron` | **NEW**: cancel a job by id |

The 3 cron tool specs are in `Tools.cronSpecifications()` and their
handlers in `Tools.cronHandlers(CronScheduler)`. The agent loop is
constructed with the merged spec + handler maps from all three
sources (file/shell + task + cron) for 11 tools total.

---

## The four layers

```
                ┌───────────────────────┐
                │  CronScheduler thread │ polls every 1s
                │  (cron_scheduler_loop)│
                └───────────┬───────────┘
                            │ matching jobs
                            ▼
                ┌───────────────────────┐
                │      cron_queue       │ LinkedList, ReentrantLock
                └───────────┬───────────┘
                            │ drainQueue()
                            ▼
                ┌───────────────────────┐
                │  AgentLoop.run()      │ drainScheduledJobs at iter start
                │  (run by REPL or      │ appends [Scheduled] {prompt} UserMessage
                │   queue processor)    │ before next model call
                └───────────────────────┘
                            ▲
                            │ tryLock(agentLock)
                ┌───────────┴───────────┐
                │  CronQueueProcessor   │ polls every 200ms
                │  (queue_processor)    │ wakes agent when queue has work
                └───────────────────────┘
```

### 1. Scheduler (daemon thread)

`CronScheduler.start()` launches a daemon thread named `cron-scheduler`
that calls `tickOnce()` every 1000ms. Each tick:
1. Read `LocalDateTime.now()` (or the injected clock).
2. For each registered job: parse the cron expression, check `matches(now)`.
3. If matching and `_last_fired[id] != minuteMarker`: push to `queue`, set `lastFired[id] = minuteMarker`.
4. If `recurring == false`: pop from `jobs` (one-shot done).

The body is wrapped in try/catch so one bad job doesn't kill the daemon.

### 2. Queue (thread-safe list)

`CronScheduler.queue` is a `LinkedList<CronJob>` guarded by the
scheduler's `ReentrantLock`. Producers: the daemon thread.
Consumers: the agent loop (via `drainQueue()`).

### 3. Queue processor (daemon thread)

`CronQueueProcessor.start()` launches a daemon thread named
`cron-queue-processor` that calls `processOnce()` every 200ms. Each
tick:
1. Check `scheduler.hasWork()`. If false, return.
2. `agentLock.tryLock()`. If held by REPL, return.
3. Re-check `hasWork()` (drained by another path).
4. Get the current history list via the supplier.
5. Invoke the on-drain consumer with the history list.

The consumer is provided by the caller (in `Main`):
```java
hist -> {
    if (hist == null) return;
    agent.run(hist);  // drainScheduledJobs re-drains on iter start
});
```

### 4. Consumer (agent loop)

`AgentLoop.run()` calls `drainScheduledJobs(history)` at the start
of every iteration. The method:
```java
private void drainScheduledJobs(List<ChatMessage> history) {
    List<CronJob> fired = scheduler.drainQueue();
    for (CronJob j : fired) {
        history.add(UserMessage.from("[Scheduled] " + j.prompt()));
        System.out.println(PURPLE + "[inject cron] " + j.prompt() + RESET);
    }
}
```

The model sees `[Scheduled] {prompt}` as a fresh user turn and
acts on it like any other user input.

---

## Concurrency model

The `ReentrantLock agentLock` is the single point of serialization
between the REPL and the queue processor.

| Holder | What it does |
|---|---|
| REPL thread (during user turn) | holds lock; calls `agent.run(history)`; releases |
| Queue processor thread | `tryLock` -- if held, skip; if free, run a turn on the agent |

Why a lock and not a different mechanism? The Python uses a
`threading.Lock` for the same reason. The agent is single-threaded
by design (one model call at a time), so two callers competing
for the loop need serialization.

`ReentrantLock` is chosen over `synchronized` because the lock is
held across the `agent.run()` call AND the agent's inner code may
want to check the lock state without re-acquiring it. The Java
port doesn't need this currently, but it makes the design
future-proof for s15+ team scenarios.

---

## Cron field matching

5-field expression: `minute hour day-of-month month day-of-week`.

### Field syntax
- `*` -- any
- `*/N` -- `value % N == 0` (e.g. `*/5` = 0, 5, 10, ..., 55)
- `a,b,c` -- any matches (e.g. `1,15,45`)
- `a-b` -- `lo <= value <= hi` (e.g. `9-17`)
- `N` -- exact (e.g. `30`)

### Field bounds
- minute 0-59
- hour 0-23
- day-of-month 1-31
- month 1-12
- day-of-week 0-6 (Sunday=0)

### Standard cron DOM/DOW OR semantics
Per `man 5 crontab`:
- minute, hour, month must all match
- if both DOM and DOW are `*`: match
- if only DOM is `*`: DOW must match
- if only DOW is `*`: DOM must match
- if both constrained: either matching is enough (OR)

Java weekday conversion: `dt.getDayOfWeek().getValue() % 7` gives
`MON=1, TUE=2, ..., SAT=6, SUN=0` (matching crontab convention).

### Date-aware `_last_fired` marker

A daily job like `0 9 * * *` will match exactly one minute
(`09:00`) for 60 seconds. Without a date marker, the daemon would
fire it 60 times.

`CronScheduler` records `_last_fired[id] = "YYYY-MM-DD HH:MM"`.
On each tick, a job fires only if the marker is different from
the current minute. This matches the Python's `minute_marker`
variable.

---

## `tickOnce()` for deterministic tests

The daemon thread's body is `tickOnce()` (public, no sleep). Tests
call `tickOnce()` directly, optionally using `setClock(LocalDateTime)`
or the constructor's `Supplier<LocalDateTime>` to make the
"current time" deterministic.

`tickOnce()` falls back to `LocalDateTime.now()` if the clock
supplier returns null. This is a convenience for tests that
don't care about the clock and just want to fire a wildcard
job.

---

## Durable persistence

`.scheduled_tasks.json` in the workdir:
```json
[
  {
    "id" : "cron_000001",
    "cron" : "0 9 * * *",
    "prompt" : "run daily report",
    "recurring" : true,
    "durable" : true
  }
]
```

- Saved after every `schedule(cron, prompt, recurring, durable=true)`,
  `cancel`, or one-shot fire.
- Loaded on startup; jobs whose expression fails validation are
  skipped with a printed warning.

---

## Cron tool spec details

### schedule_cron
```json
{
  "cron": "0 9 * * *",
  "prompt": "run daily report",
  "recurring": true,    // default true
  "durable": true       // default true
}
```
Returns `"Scheduled cron_NNNNNN: '0 9 * * *' -> run daily report"`
on success, or `"Error: <message>"` on validation failure.

### list_crons
Returns a list like:
```
  cron_000001: '0 9 * * *' -> run daily report [recurring, durable]
  cron_000002: '*/5 * * * *' -> ping [recurring, session]
```
Or `"No cron jobs. Use schedule_cron to add one."` if empty.

### cancel_cron
```json
{ "job_id": "cron_000001" }
```
Returns `"Cancelled cron_000001"` or `"Job cron_000001 not found"`.

---

## State machine

```
                       ┌─ recurring=true  ─→  stays in jobs
                       │
   cron_scheduler_loop ┤
   (every 1s)          │
                       │   ┌─ fires  ─→  cron_queue.append(job)
                       │   │            _last_fired[id] = minute_marker
                       └───┤
                           └─ no fire ─→  skip

                ┌─────────────────────────────────────────────┐
                │  cron_queue                                  │
                └──────────────┬──────────────────────────────┘
                               │ hasWork() && agentLock.tryLock()
                               ▼
                ┌─────────────────────────────────────────────┐
                │  CronQueueProcessor.processOnce()            │
                │  → onDrain(history)                         │
                │     agent.run(history)                      │
                │       drainScheduledJobs(history) at start  │
                │         [Scheduled] prompt 1                │
                │         [Scheduled] prompt 2                │
                └─────────────────────────────────────────────┘
```

---

## What's preserved from s13

- 8 tools (3 file/shell + 5 task). 3 new cron tools.
- Streaming chat pipeline (`StreamingPrinter` + `SystemPromptBuilder`).
- Section-based prompt assembly (4 sections: identity, tools, workspace, memory).
- Cache-on-unchanged-context pattern for system prompt.
- `PathSafety` rejects paths escaping the workdir.
- `TaskStore` (file-persisted task graph) and `TaskTools` (5 handlers).
- `BackgroundTasks` (daemon-thread dispatch with `<task_notification>`).
- `AgentLoop.run` is still a basic streaming + tool-dispatch loop.

## What's new in s14

- **`CronJob`** -- Java record (immutable) with `id`, `cron`, `prompt`, `recurring`, `durable`.
- **`CronFieldMatcher`** -- static `matches(field, value, lo, hi)` for single fields.
- **`CronExpr`** -- `parse(String)` + `matches(LocalDateTime)` for full expressions.
- **`CronScheduler`** -- daemon thread + queue + durable persistence. `tickOnce()` for tests.
- **`CronQueueProcessor`** -- separate daemon thread. `tryLock` on `agentLock` for idle gating.
- **`AgentLoop`** -- 8-arg constructor (gains `CronScheduler`, `ReentrantLock`).
  `drainScheduledJobs` at iter start.
- **`Tools.cronSpecifications` + `Tools.cronHandlers(scheduler)`** -- the 3 new tool specs.
- **`Main`** -- starts scheduler + queue processor, wraps REPL turns in `agentLock`.

## What's dropped (per the teaching example)

- **7-field cron** (real CC supports seconds; the teaching example
  uses standard 5-field).
- **Timezone-aware cron** (real CC has `CRON_TZ=America/Los_Angeles`;
  teaching uses the local JVM zone).
- **Edit-job tool** (no `update_cron`; cancel + reschedule is the
  teaching equivalent).
- **Multi-line shell output streaming** (real CC's `LocalShellTask`
  streams to a log file; the teaching version captures full output
  in memory).
- **Run-as-tool integration** (real CC exposes cron scheduling
  through the agent; the teaching example has the same 3 tools).
- **Cron at exact timestamps** (real CC supports both `at` and
  cron; teaching is cron-only).

---

## File format

Background state (cron jobs) is persisted to
`.scheduled_tasks.json` -- a JSON list of `{id, cron, prompt,
recurring, durable}`. Background tasks (s13) remain in-memory only.

For comparison:
- Task system (s12): `<workdir>/.tasks/<id>.json`, one file per task
- Cron system (s14): `<workdir>/.scheduled_tasks.json`, one list

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s14.Main)
```

You'll see the banner:
```
s14: Cron Scheduler -- time-triggered work via daemon thread + queue
Task directory: /path/to/your/workdir/.tasks
Scheduled jobs: /path/to/your/workdir/.scheduled_tasks.json
Type a question and hit enter. Type q to quit.
```

## Try it

1. `Schedule a cron job to run "summarize the project status" every minute`
   → The model should call `schedule_cron("* * * * *", "summarize the project status", true, true)`.
   Watch for:
   - `[cron register] cron_NNNNNN '* * * * *' -> summarize the project status`
   - On the next minute boundary: `[cron fire] cron_NNNNNN -> summarize the project status`
   - On the following turn: `[inject cron] summarize the project status`
   - `[Scheduled] summarize the project status` injected as a user message

2. `List my cron jobs`
   → `list_crons` returns the active jobs.

3. `Cancel the cron job I just created`
   → `cancel_cron` removes the job and updates `.scheduled_tasks.json`.

4. **Watch the colors**:
   - `> schedule_cron` (yellow) -- tool invocation
   - `[cron register] ...` (purple) -- daemon registered the job
   - `[inject cron] ...` (purple) -- agent loop drained the queue

5. **Check the durable file**:
   ```sh
   cat .scheduled_tasks.json
   ```

---

## Design notes

- **Four layers, not one**: scheduler, queue, queue-processor, and
  consumer are independent. Each can be replaced or extended
  without touching the others. The Python teaching example
  deliberately keeps them separate so each is small enough to
  read in one sitting.

- **DOM/DOW OR semantics**: matches the Python's
  `if both constrained, either matches` logic. Per `man 5 crontab`:
  > "Note: The day of a command's execution can be specified in
  > the following two fields -- 'day of month', and 'day of week'.
  > If both fields are restricted, the command will be run when
  > either field matches the current time."

- **ReentrantLock over synchronized**: the lock is held across
  the `agent.run()` call. The Java port uses `ReentrantLock` so
  future layers (e.g. team protocols in s16) can call `tryLock`
  with a timeout to coordinate.

- **Drain at iter start, not end**: like s13's `<task_notification>`,
  injecting at the start of the loop means notifications land
  even on the final turn where the model returns STOP without
  any new tool calls. End-of-iter would miss the final turn.

- **One cron job per `* * * * *` is fine**: the scheduler checks
  every 1s, so a `* * * * *` job fires once per minute. A
  `* * * * * *` (6-field) job would fire once per second, but
  we don't support 6-field expressions.

- **Daemon threads**: `Thread.setDaemon(true)` on both
  scheduler and queue-processor. JVM exits cleanly without
  joining. No `waitForAll()` needed.

- **Mutable `Supplier<LocalDateTime>`**: the `clock` field is
  `volatile` and a single `Supplier<LocalDateTime>`. Tests can
  inject a fixed clock via the constructor or `setClock(...)`.
  A null return from the clock falls through to `LocalDateTime.now()`
  -- this is a convenience for tests that don't care about the
  clock and just want to fire a wildcard job.

- **`drainQueue` is the contract**: the consumer is responsible
  for draining. The processor's job is to call the consumer at
  the right time. This separation lets the agent loop also
  drain directly (e.g. when the REPL hands control to the agent
  on a user turn, the agent loop's `drainScheduledJobs` fires
  first).

- **Idempotent durable save**: every schedule/cancel/fire
  rewrites the entire `.scheduled_tasks.json` file. The
  scheduler takes a lock during the rewrite so concurrent
  fires don't corrupt it. Simple and correct for the teaching
  example; a real system would batch writes or use append-only
  log.

- **Single `ReentrantLock` for the agent**: the REPL and the
  queue processor compete for it. The REPL holds it for the
  duration of a user turn; the queue processor uses
  `tryLock` -- if the REPL is busy, the processor skips this
  tick and tries again in 200ms.

- **No new tools, just 3 new specs**: 11 total. The teaching
  example deliberately keeps the tool count low to make the
  prompt manageable.

---

## Test summary

| Class | Tests | Notes |
|---|---|---|
| `CronJobTest` | 4 | record accessors, equality, one-shot, toString |
| `CronFieldMatcherTest` | 14 | wildcard, step, list, range, exact, out-of-bounds, invalid syntax |
| `CronExprTest` | 14 | parsing, validation, matching (wildcard, specific M/H, DOM, DOW, OR semantics, step, list, range) |
| `CronSchedulerTest` | 20 | schedule, cancel, list, queue dispatch, lastFired dedup, one-shot, recurring, durable save/load, invalid job skip, cancel removes from file |
| `CronQueueProcessorTest` | 4 | no work, idle+gates, busy-from-other-thread (real thread), drain injects into history |
| `AgentLoopTest` | 9 | 4 carried + 5 cron-drain (drain injects, no extra msg, multi-job, drain+tool, second run) |
| `ToolsTest` | 11 | 8 carried + 3 cron specs (schedule_cron, list_crons, cancel_cron) + 11-tool name list |
| `SystemPromptBuilderTest` | 11 | 10 carried + 1 (11-tool cache key) |
| `BackgroundTaskTest` | 4 | (carried) |
| `BackgroundTasksTest` | 14 | (carried) |
| `ShouldRunBackgroundTest` | 16 | (carried) |
| `TaskTest` | 8 | (carried) |
| `TaskStoreTest` | 19 | (carried) |
| `TaskToolsTest` | 13 | (carried) |
| `PathSafetyTest` | 4 | (carried) |
| **s14 total** | **165** | (35 new + 130 carried) |

Plus regression for s02..s13: 736 tests. **Grand total: 901 tests, 0 failures.**

The 5 new AgentLoopTest cases use a real `ReentrantLock` shared
between the test thread (REPL stand-in) and the agent loop.
The first 4 (carried smoke tests) and the 5 new cron-drain
tests all wrap the loop call in `agentLock.lock()/unlock()` to
simulate the real REPL pattern. This mirrors the Python's
`with agent_lock:` block.
