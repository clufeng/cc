# s19: MCP Plugin (Java)

Java/Maven port of [`learn-claude-code/s19_mcp_plugin`](https://github.com/anthropics/learn-claude-code/tree/main/s19_mcp_plugin).
Adds the **Model Context Protocol** so external services (mock
`docs` and `deploy` servers in this teaching version) can plug their
tools into the Lead without per-service hand-written code.

> **See also:** the [Python teaching example](../learn-claude-code/s19_mcp_plugin/code.py)
> this port is based on. This README documents only the Java/Maven-specific
> build, run, and design notes.

## What's new in s19

| Concept | Where | Behavior |
|---|---|---|
| `MCPClient` class | `MCPClient.java` | Mock for an external MCP server's `tools/list` + `tools/call`. `register(toolDefs, handlers)` simulates discovery; `callTool(name, args)` dispatches. |
| `NormalizeMcpName` | `NormalizeMcpName.java` | Regex `[^a-zA-Z0-9_-]` → `_`. Defends the `mcp__<server>__<tool>` prefix from injection. |
| `McpToolDef` record | `McpToolDef.java` | Wire-format tool definition (`name`, `description`, `inputSchema`) as returned by `tools/list`. |
| `MockServers` | `MockServers.java` | Two mock factories: `docs()` (search, get_version) and `deploy()` (trigger, status). |
| `McpRegistry` | `McpRegistry.java` | Backing store for connected servers. `connect(name)` is idempotent and validates against `MockServers`. |
| `McpToolAssembler` | `McpToolAssembler.java` | Builds the combined pool (builtin + MCP) with `mcp__<safeServer>__<safeTool>` names. |
| `MCPTools` | `MCPTools.java` | 1 Lead tool spec: `connect_mcp(name)`. |
| `AgentLoop.assembleHook` | `AgentLoop.java` | Runnable fired after a `connect_mcp` dispatch so the next model call sees the freshly-discovered MCP tools. |
| `AgentLoop.setToolSpecs/setHandlers` | `AgentLoop.java` | Mutators that the assembleHook uses to push the rebuilt pool into the agent. |

**Lead tools: 20 → 21** (the new `connect_mcp`).
**Teammate sub-tools: 8 (unchanged)** — MCP tools are Lead-only in this teaching version.

## Build

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected output: `Tests run: 2215, Failures: 0, Errors: 0, Skipped: 0`
(1886 carried from s18 + 295 from s18-only package + 34 net new from s19).

## Run

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
mvn -q exec:java
```

```
s19: MCP Plugin -- dynamic tool pool, connect_mcp Lead tool, 2 mock servers
Task directory: <workdir>/.tasks
Worktrees dir:  <workdir>/.worktrees
Scheduled jobs: <workdir>/.scheduled_tasks.json
Mailbox dir:    <workdir>/.mailboxes
Type a question and hit enter. Type q to quit.

s19 >> Connect to docs and search for "authentication"
```

## Lifecycle diagram

```
Lead REPL turn:
  history += user message
  agentLock.lock()
  AgentLoop.run(history):
     specs, handlers = McpToolAssembler.assemble(builtins, mcpRegistry)
       → [builtin tools..., mcp__docs__search, mcp__docs__get_version]
     system = assembleSystemPrompt(context)     ← "Connected MCP servers: docs"
     loop:
       response = model.chat(system, history, specs)
       if stop_reason != tool_use: break
       for tool_use in response.content:
         output = handlers[tool.name](tool.input)
         history += tool_result(tool_use_id, output)
         if tool.name == "connect_mcp":
           assembleHook.run()                   ← rebuild pool + push into agent
             → McpToolAssembler.assemble(...)  ← now includes mcp__docs__*
             → agent.setToolSpecs(newSpecs)
             → agent.setHandlers(newHandlers)
       continue loop
  agentLock.unlock()

User prompt: "Connect to docs and search for 'auth'":
  → model emits: connect_mcp("docs")
  → handler returns "Connected to MCP server 'docs'. Discovered 2 tools: ..."
  → assembleHook fires, pool rebuilt, agent gets fresh specs/handlers
  → next model call sees mcp__docs__search + mcp__docs__get_version
  → model emits: mcp__docs__search(query="auth")
  → handler (closes over client) → client.callTool("search", {query:"auth"})
  → docs client's search handler runs → "[docs] Found 3 results for 'auth'"
  → model emits final answer
```

## Concurrency model

| Thread | Role | Notes |
|---|---|---|
| REPL (`Main.main`) | Reads user input, runs Lead agent turn under `agentLock` | Calls `consumeInbox` between user turns |
| Teammate thread | Runs one `TeammateRunner.run` in an outer WORK/IDLE loop; has its own `wtCtx` | Daemon thread; exits on `shutdown_request` or 60s idle timeout |
| Cron scheduler | Own thread; ticks every 30s | Same as s14 |
| Cron queue processor | Own thread; tryLocks `agentLock` to deliver fired jobs | Same as s14 |

`connect_mcp` and `assembleHook.run()` both run under `agentLock`,
so no two pool rebuilds are concurrent. The pool mutation is
synchronous and atomic per Lead turn.

## Try-it prompts

1. **Connect and search**:
   `Connect to the docs MCP server and search for "authentication"`
2. **Connect deploy and trigger**:
   `Connect to the deploy server and trigger a deployment of auth-svc`
3. **Both servers, multiple tools**:
   `Connect both docs and deploy. List every tool you now have access to.`
4. **MCP error path**:
   `Try to connect to a server called "fake". What happens?`
5. **Round-trip via MCP**:
   `Connect to docs, get the API version. Then connect to deploy, check status of auth-svc.`

## Design notes

1. **`MCPClient` is a regular class, not a static helper.** Tests
   need to inject custom tool defs and handlers (the mock servers
   also need to produce different ones). The class is constructed
   with `new MCPClient(name)` then `register(...)`.

2. **`MockServers.factory(name)` returns `null` for unknown
   servers.** Used by `McpRegistry.connect` to distinguish
   "unknown server" from "already connected." The switch-case
   shape makes adding new mock servers a one-line change.

3. **`NormalizeMcpName` runs on both halves of the prefix.**
   `mcp__<safeServer>__<safeTool>` — a server name with spaces or
   dots can't break the prefix format. Same regex as the Python's
   `_DISALLOWED_CHARS`.

4. **Dots ARE replaced by `NormalizeMcpName`.** The character class
   `[^a-zA-Z0-9_-]` does not include `.`, so dots get replaced
   with `_`. This matches the Python regex exactly. The
   `validateName` in worktree registry (`^[A-Za-z0-9._-]{1,64}$`)
   is the OPPOSITE — there dots are allowed. The two rules serve
   different purposes; MCP names need to be prefix-safe, worktree
   names need to be filesystem-safe.

5. **`McpToolAssembler.convertSchema` falls back to `JsonStringSchema`.**
   If the server returns a property with an unknown `type` (e.g.
   `"array"` or `"object"`), we default to string. Real CC would
   do a full conversion; the teaching version keeps it simple
   because mock servers only use strings and booleans.

6. **`MCPClient.callTool` catches all `Exception`.** Real MCP
   subprocesses can die mid-call (broken pipe, timeout); we mimic
   that by wrapping thrown exceptions in a `"MCP error: ..."`
   string. The Lead sees a clean error and can retry or report.

7. **`McpRegistry.connect` is idempotent.** Second
   `connect("docs")` returns `"already connected"` and does NOT
   re-register. The mock factory would have created a NEW client
   each call, losing handler state — we explicitly avoid that.

8. **`assembleHook` is a `Runnable`, not a `Supplier<Pool>`.** The
   Runnable can mutate state in place (`agent.setToolSpecs(...)`)
   or compute-and-push. The simpler shape lets us pass the same
   hook to every `AgentLoop` constructor variant without changing
   the API.

9. **Hook fires ONCE per dispatch batch**, not per dispatched
   tool. If a single model response contains 3 `connect_mcp`
   calls, the hook runs once at the end of that batch. Rationale:
   rebuilding the pool 3 times in a row is wasteful — the second
   and third rebuilds don't change anything.

10. **`AgentLoop.setToolSpecs/setHandlers` are public mutators.**
    The pool's effective shape changes after a `connect_mcp`. We
    can't mutate the original `List` / `Map` references because
    AgentLoop stores them as instance fields. Mutators swap the
    whole collection — O(1) for typical sizes.

11. **Mock servers run as lambdas inside `MCPClient`.** There's no
    subprocess, no JSON-RPC, no real network. The trade-off: we
    lose visibility into "what real MCP traffic looks like" but
    gain hermetic, deterministic test runs.

12. **`agent.setToolSpecs` is thread-safe by virtue of `agentLock`.**
    All pool mutations happen under `agentLock`. The AgentLoop's
    `buildRequest` reads `toolSpecs`/`handlers` each turn, and
    each Lead turn runs under the lock, so the read sees a
    consistent snapshot.

13. **`MCPTools.handlers(registry)` takes the registry by
    reference.** The handler closes over `registry`; later
    `connect` calls add clients, and the next `assemble` picks
    them up. We don't snapshot the registry at handler-creation
    time.

## What's preserved / new / dropped vs Python

| Concept | Python | Java (this port) |
|---|---|---|
| `MCPClient` mock | class with `register` + `call_tool` | same shape |
| `MOCK_SERVERS` dict | `{"docs": _mock_server_docs, ...}` | `MockServers.factory(name)` switch |
| `_DISALLOWED_CHARS` | `re.compile(r'[^a-zA-Z0-9_-]')` | `NormalizeMcpName.normalize` |
| `connect_mcp` tool | 1 Lead tool | same |
| `assemble_tool_pool` | module-level function | `McpToolAssembler.assemble` |
| `mcp__<server>__<tool>` naming | double underscore | same |
| `(readOnly)` / `(destructive)` | text annotation in description | same |
| Dynamic pool rebuild | `agent_loop` checks for `connect_mcp` and rebuilds | `AgentLoop.assembleHook` Runnable |
| Tool pool rebuild after `connect_mcp` | re-runs `assemble_tool_pool` + `assemble_system_prompt` | same |
| Lead tool count | 21 (s19) | 21 (s19) |
| Teammate sub-tool count | 8 (s18) | 8 (s18) |
| Real stdio transport | not used | not used (mock) |
| OAuth flow | not used | not used |
| Multi-layer config priority | not used | not used |
| Channel reverse notifications | not used | not used |
| Per-tool permission system | not used | not used |
| Sub-agent MCP inheritance | not used | not used (teammates get fixed 8 sub-tools) |

## Test summary

| File | New tests | Total in s19 |
|---|---|---|
| NormalizeMcpNameTest | 5 (all new) | 5 |
| MCPClientTest | 5 (all new) | 5 |
| MockServersTest | 4 (all new) | 4 |
| McpRegistryTest | 7 (all new) | 7 |
| McpToolAssemblerTest | 5 (all new) | 5 |
| MCPToolsTest | 5 (all new) | 5 |
| AgentLoopDynamicPoolTest | 3 (all new) | 3 |
| All other s12-s18 carry-over | | 295 |
| **New tests in s19** | **34 new** | |
| **Carried from s18** | | 295 |
| **Total in s19 package** | | **329** |
| **Grand total (all stations)** | | **2215** |