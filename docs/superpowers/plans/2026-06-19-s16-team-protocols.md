# s16: Team Protocols — Java/Maven port

> Implements the **request/response protocol**, **request_id correlation**, and
> **teammate idle loop** from `learn-claude-code/s16_team_protocols/` in Java 17,
> Maven, and langchain4j 1.16.2. Adds 4 new tools (3 Lead + 1 teammate) and
> rewires `TeammateRunner` to idle rather than exit after 10 rounds.
> 18 tools total (14 from s15 + 4 new).

## Problem

In s15, a teammate runs 10 rounds and exits. There is no graceful shutdown
(`request_shutdown` from Lead → ack from teammate → Lead's `pending_requests`
resolves), no plan-approval workflow (`request_plan` → `submit_plan` →
`review_plan`), and the inbox is read raw — protocol responses are mixed with
ordinary messages and the Lead has no way to correlate a response to its
original request.

## Approach (matches Python teaching example exactly)

| Layer | What it does | Why |
|---|---|---|
| `Message.metadata` | `Map<String,Object>` field on the existing `Message` record (alongside `content`/`type`/`ts`). Used to carry `request_id`, `approve`, etc. | Protocol requests and responses carry a `request_id` for correlation. |
| `MessageBus.send(..., metadata)` | Overload that accepts a metadata map. | Backwards-compatible with s15's 3-arg/4-arg sends. |
| `ProtocolState` (record) | `(requestId, type, sender, target, status, payload)`. | State machine: `pending` → `approved` / `rejected`. |
| `ProtocolRegistry` | `ConcurrentHashMap<String, ProtocolState>` — in-flight requests keyed by request_id. | Lead-side correlation table. |
| `ProtocolRegistry.matchResponse(responseType, requestId, approve)` | Atomically updates the state; validates response type matches request type; ignores duplicates. | Single source of truth for protocol routing. |
| `AgentLoop.consumeInbox()` | Drains Lead's mailbox, routes protocol responses via `matchResponse`, then formats the remaining messages as `[Inbox]`. Replaces s15's `drainInbox`. | Single function so `check_inbox` tool and main loop share routing. |
| `TeammateRunner` (rewritten) | Replaces the 10-round cap with an **idle loop**: after the model returns STOP, the runner polls its inbox (with a sleep) instead of exiting. Handles `shutdown_request` (ack + exit) and `plan_approval_response` (inject `[Plan approved/rejected]`). | Real CC uses `idle_notification`; teaching example uses sleep-poll. |
| `submit_plan` (new teammate tool) | Teammate sends a `plan_approval_request` and the runner adds a `ProtocolState` to Lead's registry. | Real CC's plan mode. |
| `request_shutdown` / `request_plan` / `review_plan` (new Lead tools) | Send protocol requests; `review_plan` resolves a pending request and sends a `plan_approval_response`. | Real CC's `exitPlanMode` flow. |

### Threading model

```
REPL thread (Main)
   ↓ agentLock.lock()
AgentLoop.run(history)
   └─ drainScheduledJobs + injectBackgroundNotifications + consumeInbox (route protocol + format [Inbox])
   └─ LLM call → tool dispatch → return

TeammateRunner.run(role, prompt)  ← spawned by Lead via spawn_teammate
   while !shutdownRequested:
      inbox = bus.readInbox(name)
      dispatch protocol: shutdown_request → ack & exit; plan_approval_response → inject msg
      non_protocol → <inbox> injection
      LLM call (sub-tools: bash, read, write, send_message, submit_plan)
      if stop_reason == tool_use: dispatch tools
      else: sleep polling inbox (idle loop)
   bus.send(name, "lead", summary, type="result")
   registry.unregister(name)
```

### Why a self-contained `ProtocolRegistry`

The protocol state lives only on the Lead side. Each `request_shutdown` /
`submit_plan` call adds an entry; `matchResponse` updates it. The map is
thread-safe because teammates can ack in any order and we want a `match`
operation that is a single atomic `compute`. We don't reuse `TeammateRegistry`
because the two maps have different semantics (teammate registry = active
threads; protocol registry = pending requests).

### Why a metadata map on `Message`

We could subtype `Message` (e.g. `PlanRequest`, `ShutdownRequest`), but the
Python teaches that the teaching example is just a flat dict with optional
metadata. Keeping `Message` as a record with a `Map<String,Object> metadata`
field preserves the JSONL wire format (`metadata` is just another key) and
keeps the bus simple. The `ProtocolRegistry` is what enforces meaning on
top.

## File map

### New files

| Path | Purpose |
|---|---|
| `src/main/java/com/hb/cc/s16/ProtocolState.java` | Record holding one request's state. |
| `src/main/java/com/hb/cc/s16/ProtocolRegistry.java` | In-flight requests + matchResponse. |
| `src/main/java/com/hb/cc/s16/ProtocolTools.java` | 3 Lead spec + 3 handler static methods. |
| `src/test/java/com/hb/cc/s16/ProtocolStateTest.java` | 4 tests. |
| `src/test/java/com/hb/cc/s16/ProtocolRegistryTest.java` | 8 tests. |
| `src/test/java/com/hb/cc/s16/ProtocolToolsTest.java` | 8 tests. |
| `docs/superpowers/plans/2026-06-19-s16-team-protocols.md` | This file. |
| `doc/s16_team_protocols/README.java.md` | Java-specific run guide. |

### Updated files

| Path | Change |
|---|---|
| `src/main/java/com/hb/cc/s16/Message.java` | + `Map<String,Object> metadata` field; + `send` overload in `MessageBus`; + 4 new type constants. |
| `src/main/java/com/hb/cc/s16/MessageBus.java` | + `send(from, to, content, type, metadata)` overload. |
| `src/main/java/com/hb/cc/s16/TeammateRunner.java` | Rewrite to idle loop. + `submit_plan` sub-tool. + dispatch by `msg.type`. |
| `src/main/java/com/hb/cc/s16/TeamTools.java` | + `submit_plan` spec/handler so teammates can submit plans. The handler delegates to `ProtocolTools.submitPlan` (or a shared util). |
| `src/main/java/com/hb/cc/s16/AgentLoop.java` | `drainInbox` becomes `consumeInbox`; routes protocol responses through `protocolRegistry`. |
| `src/main/java/com/hb/cc/s16/Main.java` | Build `ProtocolRegistry`; wire `ProtocolTools`; pass to `AgentLoop` and `TeammateRunner`. |
| `src/test/java/com/hb/cc/s16/TeammateRunnerTest.java` | + idle loop tests + dispatch tests. |
| `src/test/java/com/hb/cc/s16/TeamToolsTest.java` | Update tool count to 18. |
| `src/test/java/com/hb/cc/s16/AgentLoopTest.java` | Update for `consumeInbox` rename. |
| `src/test/java/com/hb/cc/s16/ToolsTest.java` | 18 tools. |
| `src/test/java/com/hb/cc/s16/SystemPromptBuilderTest.java` | 18 tools. |
| `pom.xml` | mainClass → `com.hb.cc.s16.Main`. |

## API contracts

### `Message`

```java
public record Message(
    String from,
    String to,
    String content,
    String type,
    double ts,
    Map<String, Object> metadata   // NEW
) {
    // type constants: TYPE_MESSAGE, TYPE_RESULT
    // + TYPE_SHUTDOWN_REQUEST, TYPE_SHUTDOWN_RESPONSE,
    //   TYPE_PLAN_REQUEST, TYPE_PLAN_RESPONSE
}
```

`s15`'s `Message` already exists. Add `metadata` field with default empty map
in a compact constructor.

### `MessageBus`

```java
public void send(String from, String to, String content, String type);
public void send(String from, String to, String content, String type,
                 Map<String, Object> metadata);  // NEW
public void send(String from, String to, String content);  // type=message, no metadata
```

### `ProtocolState`

```java
public record ProtocolState(
    String requestId,
    String type,        // "shutdown" | "plan_approval"
    String sender,
    String target,
    String status,      // "pending" | "approved" | "rejected"
    String payload,     // plan text or shutdown reason
    double createdAt
) {
    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_APPROVED = "approved";
    public static final String STATUS_REJECTED = "rejected";

    public static final String TYPE_SHUTDOWN = "shutdown";
    public static final String TYPE_PLAN_APPROVAL = "plan_approval";

    public boolean isPending();
    public ProtocolState withStatus(String newStatus);  // for atomic update
}
```

### `ProtocolRegistry`

```java
public final class ProtocolRegistry {
    public void put(ProtocolState state);
    public ProtocolState get(String requestId);
    public boolean exists(String requestId);
    public void remove(String requestId);
    public int size();
    public Collection<ProtocolState> pending();  // snapshot, type=pending

    /** Atomically update state. No-op if id absent or already resolved. */
    public void matchResponse(String responseType, String requestId, boolean approve);
}
```

### `TeammateRunner.run(role, prompt)`

Loop:
1. Read inbox
2. Dispatch protocol messages by type; collect non-protocol for `<inbox>` injection
3. If shutdown requested: send ack, exit
4. Inject any non-protocol messages
5. LLM call (sub-tools)
6. If STOP: idle loop (sleep-poll inbox), break back to step 1 on new messages
7. Else (tool_use): dispatch tools, append results to history, back to step 1

Sub-tools: `bash`, `read_file`, `write_file`, `send_message`, `submit_plan`.

### `ProtocolTools`

```java
public static List<ToolSpecification> specifications();  // 3 specs
public static Map<String, ToolHandler> handlers(
    ProtocolRegistry registry, MessageBus bus, String leadName);
```

Three tools:
- `request_shutdown(teammate)` — creates ProtocolState, sends shutdown_request
- `request_plan(teammate, task)` — sends an ordinary "message" asking for a plan
- `review_plan(request_id, approve, feedback)` — resolves state, sends plan_approval_response

### `TeamTools.handlers(...)` (updated)

The Lead's spawn_teammate handler still creates a `TeammateRunner`, but the
runner now takes a `ProtocolRegistry` parameter (so the runner can route its
own outbound `submit_plan` requests — though that's done by `submit_plan`
calling `ProtocolTools.submitPlan`, so we may not need to pass the registry).

Actually: `submit_plan` is a **teammate tool**, not a Lead tool. So it
lives in `TeamTools.subSpecifications()` / `TeamTools.subHandlers()`, NOT in
`ProtocolTools`. `ProtocolTools` is for Lead-side protocol tools only.

### `AgentLoop.consumeInbox(history)`

```java
public List<Message> consumeInbox(List<ChatMessage> history) {
    if (bus == null) return List.of();
    List<Message> inbox = bus.readInbox(leadName);
    if (inbox.isEmpty()) return List.of();

    // Route protocol responses first
    for (Message m : inbox) {
        Map<String, Object> meta = m.metadata();
        if (meta == null) continue;
        Object reqIdObj = meta.get("request_id");
        if (reqIdObj == null) continue;
        if (m.type() != null && m.type().endsWith("_response")) {
            boolean approve = Boolean.TRUE.equals(meta.get("approve"));
            protocolRegistry.matchResponse(m.type(), reqIdObj.toString(), approve);
        }
    }

    // Then format any remaining (non-protocol) messages for the LLM
    StringBuilder sb = new StringBuilder("[Inbox]\n");
    for (Message m : inbox) {
        sb.append("  [").append(m.from()).append("] ")
          .append(m.content()).append("\n");
    }
    history.add(UserMessage.from(sb.toString().stripTrailing()));
    System.out.println(PURPLE + "[inject inbox] " + inbox.size() + ...);
    return inbox;
}
```

Replaces `drainInbox` (which is preserved as a deprecated alias to keep the
s15 call sites working).

## Test plan

| File | New tests | Total |
|---|---|---|
| ProtocolStateTest | 4 | 4 |
| ProtocolRegistryTest | 8 | 8 |
| ProtocolToolsTest | 8 | 8 |
| TeammateRunnerTest (rewrite + extend) | +4 | 9 |
| TeamToolsTest (add submit_plan) | +2 | 10 |
| AgentLoopTest (consumeInbox rewrite) | +2 | 14 |
| MessageBusTest (metadata overload) | +2 | 9 |
| ToolsTest | (rename 14→18) | 11 |
| SystemPromptBuilderTest | (rename 14→18) | 11 |
| **New total in s16** | **30 new** | |
| **Carried from s15** | | 195 |
| **Grand total** | | **~225** |

(Tool-count renames may shift numbers; final figure in plan vs implementation
may differ by 1-2 tests.)

## Edge cases

1. **`matchResponse` for unknown request_id**: log `[protocol] unknown request_id`,
   no-op.
2. **Type mismatch**: response is `shutdown_response` but request was `plan_approval`:
   log mismatch, no-op.
3. **Duplicate response**: state already `approved`/`rejected`: log, no-op.
4. **Empty metadata**: not a protocol message, just formatted normally.
5. **Idle loop sleep**: 1 second, matching Python. Teammate exits on
   `shutdown_request`.
6. **Tool count assertion**: total = 18 = 3 file/shell + 5 task + 3 cron +
   5 team (spawn_teammate, send_message, check_inbox, request_shutdown,
   request_plan, review_plan — wait that's 6).

Wait, let me recount: s15 had 14 = 3 + 5 + 3 + 3. s16 adds 3 Lead protocol
tools + 1 teammate submit_plan. Lead tools = 14 + 3 = 17. Teammate sub-tools
are not counted in the Lead's tool count (they're a separate spec list).

So Lead tool count goes 14 → 17.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this plan) |
|---|---|---|
| `Message.metadata` | dict | `Map<String,Object>` |
| `ProtocolState` dataclass | yes | record |
| `pending_requests` dict | yes | `ProtocolRegistry` |
| `match_response` | function | `ProtocolRegistry.matchResponse` |
| `consume_lead_inbox` | function | `AgentLoop.consumeInbox` |
| Idle loop sleep | 1 sec | 1 sec |
| `submit_plan` teammate tool | yes | yes (in `TeamTools.subHandlers`) |
| 3 Lead protocol tools | yes | yes (`ProtocolTools`) |
| Wire format | JSON dict | JSONL (already s15) |
| Concurrency | GIL | `ConcurrentHashMap` |
| Real CC's `permissionSync` | omitted in Python | omitted here too |
| Real CC's `idle_notification` flow | replaced with sleep-poll | replaced with sleep-poll |

## Steps

1. Write `ProtocolState` (record) + `ProtocolRegistry` (CHM) + extend `Message`
   with `metadata` + add `send(..., metadata)` overload to `MessageBus`.
2. Write `ProtocolTools` (3 Lead tools).
3. Rewrite `TeammateRunner.run` to idle loop + dispatch.
4. Add `submit_plan` to `TeamTools.subHandlers()`.
5. Update `AgentLoop.drainInbox` → `consumeInbox` (keep `drainInbox` as
   deprecated alias).
6. Update `Main` wiring.
7. Update test files for 17 Lead tools + new behavior.
8. Run `mvn test` — must hit ~225 tests passing.
9. Commit: docs(plan), feat, docs(README).

## Open questions

None — the Python teaches the contract clearly; the Java port is mechanical.