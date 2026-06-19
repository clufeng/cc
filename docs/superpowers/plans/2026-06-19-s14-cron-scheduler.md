# s14 — Cron Scheduler (Java port)

**Date:** 2026-06-19
**Branch:** main
**Goal:** Port `doc/s14_cron_scheduler/code.py` to Java 17 / Maven / langchain4j 1.16.2 with package `com.hb.cc.s14`. Time-triggered work: independent daemon thread polls the clock, fires matching cron jobs into a thread-safe queue, a queue-processor daemon wakes the agent when work is queued and the agent is idle.

## Scope

In: 5-field cron parser + matcher, scheduler daemon thread, queue processor daemon, 3 new tools (schedule_cron, list_crons, cancel_cron), durable job persistence, agent-loop integration (drain queue at iter start, inject `[Scheduled] {prompt}` as user message).

Out: 7-field cron (seconds), full ICU timezone support, human-friendly rescheduling, cron expression validation UI, real cron `at` semantics, edit-job tool (delete + recreate is enough).

## File map

### New files (s14)

| File | LOC | Role |
|---|---|---|
| `src/main/java/com/hb/cc/s14/CronJob.java` | ~30 | Java record: `{id, cron, prompt, recurring, durable}` |
| `src/main/java/com/hb/cc/s14/CronFieldMatcher.java` | ~70 | Static `matches(field, value, lo, hi)` — supports `*`, `*/N`, `a,b,c`, `a-b`, `N` |
| `src/main/java/com/hb/cc/s14/CronExpr.java` | ~80 | Parses + holds 5 fields; `matches(LocalDateTime)` |
| `src/main/java/com/hb/cc/s14/CronScheduler.java` | ~190 | Daemon thread, `LinkedHashMap<String, CronJob> jobs`, `LinkedList<CronJob> queue`, `ReentrantLock`, `schedule/cancel/list/drainQueue/hasWork`, durable JSON load/save |
| `src/main/java/com/hb/cc/s14/CronQueueProcessor.java` | ~70 | Daemon thread, polls 200ms, drains queue → `agent.run(history)` via the shared `ReentrantLock agentLock` |
| `src/test/java/com/hb/cc/s14/CronJobTest.java` | ~30 | 4 tests — record accessors, equality, recurring/durable flags |
| `src/test/java/com/hb/cc/s14/CronFieldMatcherTest.java` | ~120 | 14 tests — wildcard, step, list, range, exact, error cases |
| `src/test/java/com/hb/cc/s14/CronExprTest.java` | ~150 | 12 tests — match common patterns, DOM/DOW OR semantics, weekday conversion, validation |
| `src/test/java/com/hb/cc/s14/CronSchedulerTest.java` | ~250 | 16 tests — schedule, cancel, list, queue, drain idempotency, one-shot, lastFired dedup, durable save/load, error path |
| `src/test/java/com/hb/cc/s14/CronQueueProcessorTest.java` | ~80 | 4 tests — processOnce, idle/busy gating, fires only when queue has work |
| `src/test/java/com/hb/cc/s14/AgentLoopTest.java` | ~280 | 9 tests — 4 carried + 5 cron-drain (drain injects, no double-drain, idle lock semantics, etc.) |
| `src/test/java/com/hb/cc/s14/ToolsTest.java` | ~200 | 13 tests — 11 carried + 2 new tool specs |
| `src/test/java/com/hb/cc/s14/SystemPromptBuilderTest.java` | ~150 | 11 tests — 10 carried + 1 (11 tools in tools list) |
| `doc/s14_cron_scheduler/README.java.md` | ~400 | Run guide, file layout, mapping to Python, design notes, test summary |

### Updated files

| File | Change |
|---|---|
| `src/main/java/com/hb/cc/s14/AgentLoop.java` | Constructor gains 7th arg: `CronScheduler scheduler` + `ReentrantLock agentLock` (shared with queue processor). Adds `drainScheduledJobs()` at iter start, which appends `UserMessage.from("[Scheduled] " + prompt)` for each fired job. `run()` no longer wraps in agentLock; caller does. |
| `src/main/java/com/hb/cc/s14/Tools.java` | Adds 3 new tool specs (schedule_cron, list_crons, cancel_cron) and 3 handlers. |
| `src/main/java/com/hb/cc/s14/SystemPromptBuilder.java` | Tools list now has 11 entries; cache key still works. (No code change — driven by Main's handler map.) |
| `src/main/java/com/hb/cc/s14/Main.java` | Constructs `CronScheduler` + `CronQueueProcessor` + `ReentrantLock agentLock`; starts scheduler + queue-processor threads; wraps REPL turns in `agentLock.lock()/unlock()`. |
| `pom.xml` | mainClass = `com.hb.cc.s14.Main` |

### Carried from s13 (package rename only)

- `BackgroundTask.java` (unchanged from s13)
- `BackgroundTasks.java` (unchanged from s13)
- `Task.java`, `TaskStore.java`, `TaskTools.java` (unchanged)
- `PathSafety.java`, `ToolHandler.java`, `StreamingPrinter.java` (unchanged)

## API contracts

```java
// CronJob.java
public record CronJob(String id, String cron, String prompt, boolean recurring, boolean durable) {}

// CronFieldMatcher.java
public static boolean matches(String field, int value, int lo, int hi);   // returns true if field matches value

// CronExpr.java
public static CronExpr parse(String expr);            // throws IllegalArgumentException with field-specific error
public boolean matches(LocalDateTime dt);

// CronScheduler.java
public CronScheduler(Path durablePath);              // constructor
public void start();                                  // launches daemon thread (idempotent)
public CronJob | String schedule(String cron, String prompt, boolean recurring, boolean durable);
public String cancel(String jobId);
public List<CronJob> list();
public List<CronJob> drainQueue();                    // called by agent loop
public boolean hasWork();
public int size();
public void tickOnce();                               // one iteration of the scheduler body (testable)
public void shutdown();

// CronQueueProcessor.java
public CronQueueProcessor(CronScheduler scheduler,
                          ReentrantLock agentLock,
                          Consumer<List<ChatMessage>> onDrain);
public void start();                                  // launches daemon thread (idempotent)
public void processOnce();                            // one iteration (testable)
public void shutdown();
```

### AgentLoop new integration

```java
public AgentLoop(StreamingChatModel, SystemPromptBuilder, Path,
                 List<ToolSpecification>, Map<String, ToolHandler>,
                 BackgroundTasks, CronScheduler, ReentrantLock agentLock);

private void drainScheduledJobs(List<ChatMessage> history) {
    List<CronJob> fired = scheduler.drainQueue();
    for (CronJob j : fired) {
        history.add(UserMessage.from("[Scheduled] " + j.prompt()));
        System.out.println(PURPLE + "[inject cron] " + j.prompt() + RESET);
    }
}
```

`run(history)` is called **already holding `agentLock`** (caller's responsibility). At iter start, calls `drainScheduledJobs(history)` BEFORE the model call. Notification format mirrors the Python: `[Scheduled] {prompt}`.

### Queue processor wake-up

`CronQueueProcessor` runs as a daemon thread that:
1. Sleeps 200ms.
2. Checks `scheduler.hasWork()`.
3. Tries `agentLock.tryLock()`. If the agent is busy, gives up for this tick.
4. Calls `onDrain.accept(history)` (the consumer invokes `loop.run(history)`) inside a try/finally that always releases the lock.

In `Main`:
- The REPL loop wraps `agent.ask(history, query)` in `agentLock.lock()/unlock()`.
- The queue processor is given a `Consumer<List<ChatMessage>>` that calls `agent.run(history)`.

This is the same shape as the Python's `agent_lock` + `queue_processor_loop`.

## Design notes

### Cron field matcher (5-field)

```
*         → any
*/N       → value % N == 0
a,b,c     → any matches
a-b       → lo ≤ value ≤ hi
N         → value == N
```

Field bounds: minute 0–59, hour 0–23, dom 1–31, month 1–12, dow 0–6 (Sunday=0).

`CronFieldMatcher.matches(field, value, lo, hi)` returns `boolean`. Validation is done separately in `CronExpr.parse` so the matcher stays a pure function. Validation rejects `*` followed by junk (`*5`), negative numbers, ranges out of bounds, step ≤ 0, etc.

### Cron expression matching — DOM/DOW OR semantics

Standard cron rule: minute, hour, month must all match. For DOM and DOW:
- Both `*` → true (only the M/H/Mo constraint fires)
- One `*`, other constrained → other must match
- Both constrained → either matching is enough (OR)

This matches the Python's behavior and standard cron semantics (per `man 5 crontab`):
> Note: The day of a command's execution can be specified in the following two fields — 'day of month', and 'day of week'. If both fields are restricted (i.e., are not *), the command will be run when either field matches the current time.

Weekday conversion: Java's `DayOfWeek` is `MONDAY=1..SUNDAY=7`; cron uses `SUNDAY=0..SATURDAY=6`. Conversion: `(dt.getDayOfWeek().getValue() % 7)` gives `MON=1, TUE=2, ..., SUN=0` — exactly the crontab convention.

### Date-aware `_last_fired` marker

The Python's `_last_fired[job_id] = "YYYY-MM-DD HH:MM"` is what makes recurring daily jobs not double-fire on day-2. The cron polling interval is 1s, and a daily job like `0 9 * * *` will match exactly one minute (`09:00`) for the entire 60-second window — without the date marker, it would fire 60 times.

Java's `LocalDateTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))` gives the same string.

### `tickOnce()` for deterministic tests

`CronScheduler` exposes `tickOnce()` which does the body of one iteration (no sleep). The daemon thread just calls `tickOnce()` in a `while(!shutdown)` loop with `Thread.sleep(pollIntervalMs)`. Tests call `tickOnce()` directly with a fixed `LocalDateTime` injected via a `Clock`-style seam — the scheduler accepts an optional `Supplier<LocalDateTime>` clock; default is `LocalDateTime.now()`.

For tests that need precise timing, the test passes `() -> LocalDateTime.of(2026, 6, 19, 9, 0)` so the scheduler's view of "now" is deterministic. The scheduler constructor takes the clock supplier; default uses `LocalDateTime.now`.

### One-shot jobs

`recurring=false` → after firing, the job is removed from `scheduled_jobs`. The fired job is still pushed to `cron_queue` so the agent sees it. The Python's order is: push to queue, set lastFired, then pop from scheduled_jobs.

### Durable persistence

`.scheduled_tasks.json` in the workdir. JSON list of `{id, cron, prompt, recurring, durable}`. Load on startup; save after every schedule/cancel/fire of a durable job. Loaded jobs that fail validation are skipped with a printed warning (matches Python's try/except).

### Daemon threads

Both the scheduler and queue processor use `setDaemon(true)`. JVM exits cleanly without joining. The teaching example doesn't need graceful shutdown — the REPL's stdin EOF triggers a natural JVM exit.

## RED→GREEN task breakdown

| # | Test file | Tests | RED state |
|---|---|---|---|
| 1 | CronJobTest | 4 | Missing `CronJob` record |
| 2 | CronFieldMatcherTest | 14 | Missing `CronFieldMatcher.matches(...)` |
| 3 | CronExprTest | 12 | Missing `CronExpr` |
| 4 | CronSchedulerTest | 16 | Missing `CronScheduler` |
| 5 | CronQueueProcessorTest | 4 | Missing `CronQueueProcessor` |
| 6 | AgentLoopTest | 9 (4 carried + 5 new) | Missing 7-arg AgentLoop constructor |
| 7 | ToolsTest | 13 (11 carried + 2 new) | Missing schedule_cron/list_crons/cancel_cron specs |
| 8 | SystemPromptBuilderTest | 11 (10 carried + 1 new) | OK — no production change, just new tool list size |
| **Total** | — | **83 new** | — |

The `SystemPromptBuilder` is unchanged; the +1 test is just an assertion that the 11-tool tools list passes through. The carried s12/s13 tests stay green throughout.

## Commit plan

1. `docs(s14): add implementation plan` (this file)
2. `feat(s14): add CronJob, CronFieldMatcher, CronExpr, CronScheduler`
3. `feat(s14): add CronQueueProcessor, AgentLoop drain, cron tools, Main wiring`
4. `docs(s14): add Java README`

## Verification

- `mvn -q test` must show **all s02..s14 tests pass, 0 failures, 0 errors**.
- Cumulative test count: previous (736) + new (83) - 9 (s13 AgentLoop tests, replaced with 9 new) = **810 tests** (s14 AgentLoopTest stays at 9).
- Working tree clean before each commit; conventional commit messages.
- `git log --oneline -4` shows the 4 new commits at the top of main.
