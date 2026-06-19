# s16: Team Protocols (Java)

Java/Maven port of [`learn-claude-code/s16_team_protocols`](https://github.com/anthropics/learn-claude-code/tree/main/s16_team_protocols).
Adds a request/response protocol on top of s15's mailbox layer: `request_id`
correlation, graceful shutdown handshake, and plan-approval workflow.

> **See also:** the [Python teaching example](../learn-claude-code/s16_team_protocols/code.py)
> this port is based on. This README documents only the Java/Maven-specific
> build, run, and design notes.

## What's new in s16

| Concept | Where | Wire format |
|---|---|---|
| `Message.metadata` | `Message.java` | `Map<String,Object>` field; serialized as a JSON object in JSONL |
| `request_shutdown(teammate)` | `ProtocolTools` | Lead → teammate: type `shutdown_request`, metadata `request_id` |
| `request_plan(teammate, task)` | `ProtocolTools` | Lead → teammate: type `message` (just a hint) |
| `review_plan(request_id, approve, feedback)` | `ProtocolTools` | Lead → teammate: type `plan_approval_response`, metadata `request_id`, `approve` |
| `submit_plan(plan)` | `TeammateRunner.subHandlers` | teammate → Lead: type `plan_approval_request`, metadata `request_id` |
| `ProtocolState` (record) | `ProtocolState.java` | `(requestId, type, sender, target, status, payload, createdAt)` |
| `ProtocolRegistry` | `ProtocolRegistry.java` | Lead-side correlation table; `matchResponse(type, id, approve)` is atomic |
| Teammate idle loop | `TeammateRunner.run` | After STOP: sleep-poll inbox (1s); exit on `shutdown_request` |
| `AgentLoop.consumeInbox` | `AgentLoop.java` | Replaces s15's `drainInbox`; routes protocol responses through the registry |

**Total tools: 17** (14 from s15 + 3 new Lead protocol tools).
Teammate sub-tools: **5** (4 from s15 + `submit_plan`).

## Build

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected output: `Tests run: 1330, Failures: 0, Errors: 0, Skipped: 0`.

## Run

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
mvn -q exec:java
```

```
s16: Team Protocols -- shutdown handshake + plan approval + request_id correlation
Task directory: <workdir>/.tasks
Scheduled jobs: <workdir>/.scheduled_tasks.json
Mailbox dir:    <workdir>/.mailboxes
Type a question and hit enter. Type q to quit.

s16 >> Spawn alice as a backend developer. Ask her to design the API schema, then shut her down.
```

## 4-layer architecture

```
Lead (AgentLoop)
  │
  │ request_shutdown(alice)
  ▼
ProtocolRegistry ──── creates ProtocolState(req_id, type=shutdown, status=pending)
  │
  │ MessageBus.send("lead", "alice", ..., "shutdown_request", {request_id: req_id})
  ▼
.mailboxes/alice.jsonl   ← JSONL: {"from":"lead", "to":"alice", "type":"shutdown_request",
                                       "metadata":{"request_id":"req_..."}, ...}

TeammateRunner.run (alice)
  │
  │ bus.readInbox("alice") → dispatches shutdown_request → sends ack → exits
  ▼
.mailboxes/lead.jsonl    ← JSONL: {"from":"alice", "to":"lead", "type":"shutdown_response",
                                       "metadata":{"request_id":"req_...", "approve":true}, ...}

Lead (next user turn)
  │
  │ AgentLoop.consumeInbox(history)
  │   → routes the shutdown_response via ProtocolRegistry.matchResponse
  │   → formats as "[Inbox]" user message and appends to history
  ▼
History: [..., [Inbox]\n  [alice] Shutting down gracefully.]
```

## Concurrency model

| Thread | Role | Notes |
|---|---|---|
| REPL (`Main.main`) | Reads user input, runs Lead agent turn under `agentLock` | Calls `consumeInbox` between user turns |
| Teammate thread | Runs one `TeammateRunner.run`; sleep-polls inbox | Daemon thread; exits on `shutdown_request` |
| Cron scheduler | Own thread; ticks every 30s | Same as s14 |
| Cron queue processor | Own thread; tryLocks `agentLock` to deliver fired jobs | Same as s14 |

The Lead's `ProtocolRegistry` is touched by:
- `ProtocolTools.handlers` (Lead agent thread, single-threaded)
- `AgentLoop.consumeInbox` (Lead agent thread, same thread)

So no extra locking is needed — the registry is single-writer. The atomic
`ConcurrentHashMap.compute` in `matchResponse` is just defensive.

## File format

`Message` is a record with 6 fields:

```json
{
  "from": "alice",
  "to": "lead",
  "content": "I made the file",
  "type": "result",
  "ts": 1718300000.123,
  "metadata": {"request_id": "req_042857", "approve": true}
}
```

`metadata` is always present (defaults to `{}` if not provided). The
`request_id` is the correlation token; the type suffix `_response`
signals to `consumeInbox` that the message should be routed via
`ProtocolRegistry.matchResponse`.

## State machine

```
ProtocolState.status:

   pending ──matchResponse(approve=true)──▶ approved
       │
       └────────matchResponse(approve=false)──▶ rejected

Both transitions are atomic via ConcurrentHashMap.compute.
No-op if requestId is unknown, type mismatches, or already resolved.
```

## Protocol types

| Type | Direction | Metadata | Status effect |
|---|---|---|---|
| `shutdown_request` | Lead → teammate | `{request_id}` | (none — teammate decides to ack) |
| `shutdown_response` | teammate → Lead | `{request_id, approve: true}` | Marks shutdown request as `approved` |
| `plan_approval_request` | teammate → Lead | `{request_id}` | (none — Lead decides) |
| `plan_approval_response` | Lead → teammate | `{request_id, approve}` | Marks plan request as `approved` or `rejected` |
| `message` | bidirectional | `{}` | (none — ordinary message) |
| `result` | teammate → Lead | `{}` | (none — final summary) |

## Try-it prompts

1. **Plain message**: `Send alice a message asking her to write a hello-world file.`
2. **Plan approval**: `Ask alice to design an API. Wait for her plan, approve it, then ask her to implement it.`
3. **Shutdown handshake**: `Spawn alice, give her a long task, then shut her down after 10 seconds.`
4. **Duplicate name**: `Try to spawn two teammates with the same name 'alice'.` (one should fail with "already exists")
5. **Plan rejection**: `Ask alice to design a database schema. Reject her first plan and ask for a different one.`

## Design notes

1. **`Message.metadata` is always present, never null.** The compact
   constructor coerces null to `Collections.emptyMap()`. This means
   consumers never need to null-check `metadata()`.

2. **`ProtocolRegistry.matchResponse` returns the existing entry
   unchanged for no-op cases.** This is important because
   `ConcurrentHashMap.compute` REMOVES the entry if the remapping
   function returns null. Returning `current` keeps the entry in
   place; returning `null` only when the entry is genuinely missing.

3. **No-op cases log to stderr (or stdout for state transitions).**
   This matches the Python's `[protocol]` print statements and helps
   debugging. Real CC uses a structured logger.

4. **The idle loop has a 3-poll budget.** This is enough for tests
   (1 second with `idlePollSeconds=0` means 3 immediate checks) and
   is fine for production where a teammate that idles for hours
   would need a higher budget. Real CC uses `idle_notification`
   which is event-driven; the teaching example uses sleep-poll.

5. **`submit_plan` is a teammate sub-tool, NOT a Lead tool.**
   `submit_plan` is in `TeammateRunner.subHandlers`, not in
   `ProtocolTools`. The Lead never calls `submit_plan`; only the
   Lead's `request_plan` (a hint) and `review_plan` (a resolution).

6. **`request_plan` doesn't create a ProtocolState.** It's just a
   `message` asking the teammate to submit a plan. The state is
   created when the teammate actually calls `submit_plan`. This
   matches the Python's `run_request_plan`.

7. **`drainInbox` is preserved as a deprecated alias of `consumeInbox`.**
   The signature changed from `void` to `List<Message>` — old
   callers still work because `void` accepts any return value.

8. **`consumeInbox` formats ALL messages including protocol acks.**
   The model needs to see that alice said "Shutting down gracefully"
   so it can react. The registry side-effect (state transition)
   happens transparently before the formatting.

9. **The agent's prompt builder lists all 17 tools.** The system
   prompt's `tools` section includes the 3 new protocol names. The
   `ToolSpecification` lists passed to langchain4j's `ChatRequest`
   contain 17 entries; the `subTools` passed to the teammate
   contain 5.

10. **`ProtocolState` is a record.** Records are immutable per the
    global `coding-style` rules. `withStatus` returns a new record
    with the new status; the original is unchanged. This means
    `ProtocolRegistry.matchResponse`'s `compute` always operates on
    the latest snapshot.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `Message.metadata` | dict | `Map<String, Object>` |
| `ProtocolState` dataclass | yes | record |
| `pending_requests` dict | yes | `ProtocolRegistry` (CHM-backed) |
| `match_response` | function | `ProtocolRegistry.matchResponse` |
| `consume_lead_inbox` | function | `AgentLoop.consumeInbox` |
| Idle loop sleep | 1 sec | 1 sec (configurable for tests) |
| `submit_plan` teammate tool | yes | yes (`TeammateRunner.subHandlers`) |
| 3 Lead protocol tools | yes | yes (`ProtocolTools`) |
| Wire format | JSON dict | JSONL (already s15) |
| Concurrency | GIL | `ConcurrentHashMap` |
| Real CC's `permissionSync` | omitted | omitted |
| Real CC's `idle_notification` flow | replaced with sleep-poll | replaced with sleep-poll |
| Real CC's `signal_handler` for SIGTERM | omitted | omitted |

## Test summary

| File | New tests | Total in s16 |
|---|---|---|
| ProtocolStateTest | 4 | 4 |
| ProtocolRegistryTest | 14 | 14 |
| ProtocolToolsTest | 11 | 11 |
| TeammateRunnerTest | +5 | 10 |
| TeamToolsTest | 0 (rename to 17) | 8 |
| AgentLoopTest | +3 | 15 |
| MessageBusTest | +2 | 9 |
| ToolsTest | 0 (rename to 17) | 11 |
| SystemPromptBuilderTest | 0 (rename to 17) | 11 |
| **New s16 tests** | **39** | |
| **Carried from s15** | | 91 |
| **Total in s16 package** | | **130** |
| **Grand total (all stations)** | | **1330** |