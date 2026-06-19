# s15: Agent Teams — Java/Maven port

> Implements the **teammate** abstraction from `learn-claude-code/s15_agent_teams/`
> in Java 17, Maven, and langchain4j 1.16.2. Adds a file-based
> `MessageBus`, a `TeammateRegistry`, a self-contained `TeammateRunner`
> (10-round sub-agent), and 3 new Lead tools (`spawn_teammate`,
> `send_message`, `check_inbox`). 14 tools total (11 from s14 + 3 new).

## Problem

A single agent's context window is finite. "Refactor the entire backend"
spans auth, db, api, tests — by the time the agent reaches the API
layer, auth details are gone. The s06 sub-agent solves the "one-shot
context isolation" problem but not the **team coordination** problem:
agents that can run in parallel, communicate, and idle/wake on inbox
messages.

## Approach (matches Python teaching example exactly)

| Layer | What it does | Why |
|---|---|---|
| `MessageBus` | File-based mailboxes at `<workdir>/.mailboxes/<name>.jsonl`. `send` appends; `read` returns + unlinks. | Cross-thread, cross-process observable state. |
| `TeammateRegistry` | `ConcurrentHashMap<String, Thread>` — active teammates keyed by name. | Name uniqueness; (optional) future `joinAll` for shutdown. |
| `TeammateRunner` | Self-contained 10-round sub-agent loop with **4 tools** (bash, read_file, write_file, send_message). Sends a final summary to Lead's inbox when done. | Isolate the teammate's context window from Lead. |
| `TeamTools` | 3 new Lead tools: `spawn_teammate`, `send_message`, `check_inbox`. Specs + handlers, wires `MessageBus` + `TeammateRunner`. | Lead's interface to the team. |
| `AgentLoop.drainInbox()` | Public method on `AgentLoop`; called from `Main` between user turns. Pulls Lead's inbox and injects as `[Inbox]` user message. | Asynchronous teammate results surface in the next user turn. |

### Threading model

```
REPL thread (Main)
   ↓ agentLock.lock() / unlock()
AgentLoop.run(history)
   └─ drainScheduledJobs + injectBackgroundNotifications
   └─ LLM call → tool dispatch → return
   ↓ release agentLock
Main: drainInbox(history)  ← NEW for s15, called between user turns

TeammateRunner.run(role, prompt)  ← spawned by Lead via spawn_teammate
   for round in 0..9:
      inbox = bus.readInbox(name)
      if inbox: history += <inbox>{...}</inbox>
      LLM call with sub-tools (bash, read, write, send_message)
      if stop_reason != tool_use: break
      dispatch tools
   bus.send(name, "lead", final_summary, type="result")
   registry.remove(name)
```

### Why the runner is a self-contained sub-loop (not `AgentLoop`)

The Lead's `AgentLoop` is wired to the Lead's `CronScheduler`,
`BackgroundTasks`, and `ReentrantLock`. Reusing it for a teammate
would require:
- a per-teammate scheduler (or a `null` scheduler), and
- per-teammate lock (or no lock, since the teammate has no queue processor).

A self-contained `TeammateRunner` with its own (private) loop is
simpler, easier to test (no need to mock cron/backgrounds), and
matches the Python structure (`def run(): ...`). The 4 sub-tools
are built directly in the runner.

## File map

### New files

| Path | Purpose |
|---|---|
| `src/main/java/com/hb/cc/s15/MessageBus.java` | File-based mailbox bus. |
| `src/main/java/com/hb/cc/s15/TeammateRegistry.java` | Active teammates map. |
| `src/main/java/com/hb/cc/s15/TeammateRunner.java` | 10-round sub-agent loop. |
| `src/main/java/com/hb/cc/s15/TeamTools.java` | 3 spec + 3 handler static methods. |
| `src/test/java/com/hb/cc/s15/MessageBusTest.java` | 6 tests. |
| `src/test/java/com/hb/cc/s15/TeammateRegistryTest.java` | 4 tests. |
| `src/test/java/com/hb/cc/s15/TeammateRunnerTest.java` | 5 tests. |
| `src/test/java/com/hb/cc/s15/TeamToolsTest.java` | 5 tests. |
| `docs/superpowers/plans/2026-06-19-s15-agent-teams.md` | This file. |
| `doc/s15_agent_teams/README.java.md` | Java-specific run guide. |

### Updated files (carried from s14 with s15 changes)

| Path | Change |
|---|---|
| `src/main/java/com/hb/cc/s15/AgentLoop.java` | + `MessageBus bus` + `String leadName` params; + public `drainInbox(history)` method. |
| `src/main/java/com/hb/cc/s15/Main.java` | Build `MessageBus`, `TeammateRegistry`, `TeamTools`; wire into `AgentLoop`; call `drainInbox` after each turn. |
| `src/test/java/com/hb/cc/s15/AgentLoopTest.java` | + 3 new tests for `drainInbox` (carry 9 from s14). |
| `src/test/java/com/hb/cc/s15/ToolsTest.java` | specNames helper adds 3 team tools; `specifications_containsAllElevenExpectedToolNames` → **14** tools. |
| `src/test/java/com/hb/cc/s15/SystemPromptBuilderTest.java` | update `buildContext_worksWithElevenToolNames` → **14** tools. |
| `pom.xml` | mainClass → `com.hb.cc.s15.Main`. |

## API contracts

### `MessageBus`

```java
public final class MessageBus {
    public MessageBus(Path mailboxDir);  // creates dir if missing
    public void send(String from, String to, String content, String type);
    public void send(String from, String to, String content);  // type="message"
    public List<Message> readInbox(String agent);  // destructive: deletes file
    public boolean hasMailbox(String agent);  // for tests
}

public record Message(String from, String to, String content, String type, double ts) {}
```

Format on disk: `<mailboxDir>/<agent>.jsonl`, one JSON object per line.
Fields: `from`, `to`, `content`, `type`, `ts` (epoch seconds).

### `TeammateRegistry`

```java
public final class TeammateRegistry {
    public boolean isActive(String name);
    public void register(String name, Thread thread);
    public void unregister(String name);
    public Set<String> activeNames();
}
```

Backed by `ConcurrentHashMap`. Naming follows `camelCase` (not the
s14 cron registry's LinkedHashMap) because insertion order doesn't
matter here.

### `TeammateRunner`

```java
public final class TeammateRunner {
    public static final int DEFAULT_MAX_ROUNDS = 10;

    public TeammateRunner(StreamingChatModel model,
                         Path workdir,
                         MessageBus bus,
                         TeammateRegistry registry,
                         String name,
                         int maxRounds);

    public TeammateRunner(StreamingChatModel model,
                         Path workdir,
                         MessageBus bus,
                         TeammateRegistry registry,
                         String name);  // uses DEFAULT_MAX_ROUNDS

    /** Sub-agent loop. Sends final summary to Lead when done. */
    public String run(String role, String prompt);
}
```

### `TeamTools`

```java
public static List<ToolSpecification> specifications();
public static Map<String, ToolHandler> handlers(
        StreamingChatModel model,
        Path workdir,
        MessageBus bus,
        TeammateRegistry registry,
        String leadName);
```

### `AgentLoop` (additions)

```java
public AgentLoop(StreamingChatModel model,
                 SystemPromptBuilder promptBuilder,
                 Path workdir,
                 List<ToolSpecification> toolSpecs,
                 Map<String, ToolHandler> handlers,
                 BackgroundTasks bgTasks,
                 CronScheduler scheduler,
                 ReentrantLock agentLock,
                 MessageBus bus,           // s15
                 String leadName);         // s15

/** Drain Lead's inbox and inject each as a [Inbox] user message.
 *  Public so Main can call between user turns. */
public void drainInbox(List<ChatMessage> history);
```

## RED→GREEN task breakdown

| Task | TDD step | Files touched |
|---|---|---|
| #104 | Plan (this doc) | (new) |
| #105 | Scaffold: copy s14/*.java → s15/, package rename, pom.xml mainClass | pom.xml, 14 .java files |
| #106 | RED: write 4 new test files (MessageBusTest, TeammateRegistryTest, TeammateRunnerTest, TeamToolsTest) + extend AgentLoopTest, ToolsTest, SystemPromptBuilderTest for 14-tool expectations. | 7 test files |
| #107 | GREEN: implement MessageBus, TeammateRegistry, TeammateRunner, TeamTools. Update AgentLoop constructor + add drainInbox. Update Main wiring. | 4 new prod files + 2 updates |
| #108 | Final verification: mvn test → all green, ≥950 tests. | (none) |
| #109 | Doc + commits. | 1 new doc, 3 commits |

## Design notes

### Destructive `readInbox` is a teaching simplification

The Python's `read + unlink` race is acknowledged: "if two threads
read the same inbox at the same time, both might get the same lines
and one of them deletes the file before the other reads it — losing
messages." Java's `Files.readString` + `Files.delete` is the same
pattern. The Java port uses `synchronized (bus)` around the
read+delete block to make it single-thread-safe (but still
file-system-racy with external processes). For the teaching example
this is sufficient.

### `TeammateRunner` is a `final` class with one public method

The runner owns: a private `List<ChatMessage> history`, a private
`String systemPrompt`, and a private sub-`Map<String, ToolHandler>`.
The constructor sets everything up; `run` is the only entry point.
This keeps the API surface small and the state encapsulated.

### `drainInbox` is between user turns, not inside the loop

Inbox draining happens **after** `agent.run()` returns in `Main`, not
inside the `while(true)` loop. The Python does it this way:
"教学版在用户输入循环外注入" (teaching version injects outside the
user-input loop). The reason: we don't want a teammate to deliver
mid-tool-execution; we want the Lead to finish its current turn,
then see the new state.

### `TeamTools.handlers` takes 5 args

This is the most-coupled method we've written so far. It needs the
model (to spawn a runner), the workdir (for file tools inside
teammates), the bus (for send_message), the registry (for
spawn_teammate), and the lead name (to know who to send the final
summary to). Keeping all five in the handler map closure is cleaner
than passing them through `args` to a single static handler.

### `Message` is a `record`

Immutable per the global rules. JSON-serializable via Jackson. Test
assertions are cleaner with `record` accessors than with
`getFrom()/setFrom()`.

### `tools` count

11 (s14) → 14 (s15). `specNames()` helper in `ToolsTest` is updated
to include `TeamTools.specifications()`. `SystemPromptBuilder`'s
"Available tools" line lists all 14.

## Test breakdown (target: +32 new tests, ~933 total)

| File | New | Notes |
|---|---|---|
| `MessageBusTest` | 6 | send→read, multi-msg, destructive read, type field, multi-agent, hasMailbox |
| `TeammateRegistryTest` | 4 | initial empty, register/unregister, isActive, activeNames |
| `TeammateRunnerTest` | 5 | max-rounds limit, sends summary to Lead on finish, reads inbox between rounds, simplified tool set, run blocks until done |
| `TeamToolsTest` | 5 | spec list (3 tools), spawn handler, send handler, check handler, total tool count 14 |
| `AgentLoopTest` (extend) | +3 | drainInbox appends as user msg, no-inbox no-extra, inbox present + tool use |
| `ToolsTest` (extend) | +1 | specNames contains all 14 expected |
| `SystemPromptBuilderTest` (extend) | +1 | buildContext works with 14 tool names |

## Run guide (Java)

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
mvn -q exec:java
```

Try:

```
s15 >> Spawn alice as a backend developer. Ask her to create a file called schema.sql with a users table.
   > spawn_teammate  Teammate 'alice' spawned as backend developer
   alice thread: > bash  echo done
   alice thread: > send_message  Sent to lead

... a few seconds pass, alice thread completes ...

s15 >>
   [Inbox: 1 messages injected]
   From alice: Done. I created schema.sql with a users table.
```

## Out of scope (deferred to later stations)

- Permission bubbling (Lead ↔ teammate approval flow) — real CC has
  this; teaching example omits. Mentioned in README.java.md.
- Teammate `idle_notification` loop (real CC) — teaching caps at 10
  rounds.
- Shutdown handshake — that's s16 (Team Protocols).
- Worktree isolation per teammate — that's s18.
