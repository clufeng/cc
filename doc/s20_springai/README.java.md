# s20: Comprehensive Agent — Spring AI port (Java)

Spring AI 1.1.8 port of the s20 teaching station. The
[`com.hb.cc.s20`](../s20_comprehensive/README.java.md) package is
the canonical reference (langchain4j-based); this
`com.hb.cc.springai` package is a parallel implementation that
shows how the same s20 design maps onto the Spring AI stack.

The **focus is the s20 teaching value**: layered compaction,
recovery (retry + fallback), todo nudge, skill registry, the
`compact` tool short-circuit, and the four new Lead tools
(`edit_file`, `glob`, `compact`, `todo_write`, `load_skill`,
`task`). The Spring AI port deliberately keeps the s20 tool
dispatch model — a `Map<String, ToolHandler>` map — and uses
Spring AI's `FunctionToolCallback` only at the call boundary to
hand the tools to the model.

> **See also:** the [s20 langchain4j port](../s20_comprehensive/README.java.md)
> and the [Python teaching example](../learn-claude-code/s20_comprehensive/code.py)
> this port is based on. This README documents only the
> Spring-AI-specific build, run, and design notes.

## What's in the springai package

| File | Purpose |
|---|---|
| `Main.java` | Entry point. Builds the Anthropic chat model, wires tools, reads user input from stdin. |
| `AgentLoop.java` | The driver loop: todo nudge, memory inject/extract, model call, tool dispatch, compact short-circuit. |
| `ToolHandler.java` | Functional interface `String execute(Map<String, Object>)` — the dispatch contract. |
| `Tools.java` | 9 Lead tool implementations (`bash`, `read_file`, `write_file`, `edit_file`, `glob`, `compact`, `todo_write`, `load_skill`, `task`). Specs are built as Spring AI `ToolDefinition`s; handlers are wrapped into `FunctionToolCallback`s at call time. |
| `Compactor.java` | `estimateSize`, `microCompact`, `snipCompact`. Cheap layered compaction helpers. |
| `Recovery.java` | `withRetry(fn, state, fallback)` and `isPromptTooLongError`. |
| `RecoveryState.java` | Per-turn retry/fallback state. |
| `SkillRegistry.java` | Scans `<workdir>/skills/<name>/SKILL.md`; `listSkills()` / `loadSkill(name)`. |
| `SubAgent.java` | One-shot sub-agent: 5 fixed sub-tools, fresh model call, returns final text. |
| `Memory.java` | Persistent cross-session memory: LLM select + keyword fallback, extract after each turn, consolidate at threshold. |
| `MemoryConfig.java` | Configuration record (memoryDir, maxRelevantItems=5, consolidateThreshold=10). |
| `TodoTracker.java` | In-memory todos + `roundsSinceTodo` counter. |
| `BackgroundTasks.java` | Daemon-thread dispatch and `collectCompleted` notifications. |
| `BackgroundTask.java` | Per-task status (RUNNING → COMPLETED). |
| `SystemPromptBuilder.java` | Section-based prompt assembler with deterministic cache. |
| `PathSafety.java` | Refuses path-escape attempts. |
| `MCPClient.java` | MCP HTTP client for stdio servers (`/api/tools`, `/api/call`). |
| `MCPTools.java` | `connect_mcp` tool and MCP tool registry. |
| `McpRegistry.java` | Tracks connected MCP servers. |
| `McpToolAssembler.java` | Assembles MCP tools from server specs + local handlers. |
| `MockServers.java` | Starts 2 mock MCP servers on random ports for testing. |
| `NormalizeMcpName.java` | Converts `mcp__server__tool` to `server:tool`. |
| `McpToolDef.java` | MCP tool definition record (name, description, inputSchema). |
| `CronExpr.java` | Cron expression parser (5-field). |
| `CronFieldMatcher.java` | Matches a single cron field against a value. |
| `CronJob.java` | Persistent cron job record (id, expr, prompt, last-run). |
| `CronScheduler.java` | Daemon-thread scheduler with `.scheduled_tasks.json` persistence. |
| `CronQueueProcessor.java` | Wakes the agent when cron work is queued and agent is idle. |
| `Task.java` | Persistent task record (id, subject, status, assignee). |
| `TaskStore.java` | File-persisted task board under `.tasks/`. |
| `TaskTools.java` | `list_tasks`, `claim_task`, `complete_task` tools. |
| `MessageBus.java` | File-based JSONL mailbox per agent under `.mailbox/`. |
| `Message.java` | Mailbox message record (from, to, content, type, ts, metadata). |
| `ProtocolState.java` | In-flight protocol state (requestId, type, status). |
| `ProtocolRegistry.java` | Lead-side correlation table for protocol requests. |
| `ProtocolTools.java` | `request_shutdown`, `request_plan`, `review_plan` tools. |
| `TeamTools.java` | `spawn_teammate`, `send_message`, `check_inbox` tools. |
| `TeammateRegistry.java` | Tracks active teammate threads. |
| `TeammateRunner.java` | Runs one teammate in a daemon thread (work phase + idle poll). |
| `AutonomousAgent.java` | `idlePoll` helper for background agents. |
| `WorktreeRegistry.java` | Manages git worktrees under `.worktrees/`. |
| `WorktreeTools.java` | `create_worktree`, `drop_worktree`, `list_worktrees` tools. |
| `WorktreeEvent.java` | Worktree lifecycle event (CREATED, DROPPED, etc.). |
| `SubAgent.java` | One-shot sub-agent (5 fixed sub-tools, 30-iteration cap). |
| `Recovery.java` | `withRetry` wrapper (3-attempt, 429/529-aware, fallback swap). |
| `RecoveryState.java` | Per-turn retry/fallback state machine. |
| `Compactor.java` | Layered compaction: `estimateSize`, `microCompact`, `snipCompact`. |
| `TodoTracker.java` | In-memory todos + `roundsSinceTodo` counter + nudge. |
| `SkillRegistry.java` | Scans `<workdir>/skills/<name>/SKILL.md`. |
| `BackgroundTasks.java` | Daemon-thread background task dispatch. |
| `BackgroundTask.java` | Per-background-task status. |

The springai port includes **all s20 features** (MCP s19, Cron s14,
Task s12, Teams s15–s17, Worktrees s18) — the README table below
marks only the langchain4j-specific streaming adapter as dropped.

## Build

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected output: `Tests run: 2632, Failures: 0, Errors: 0,
Skipped: 0` (2579 carried from s01..s20 langchain4j packages +
53 new from the springai package).

## Run

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export ANTHROPIC_MODEL=claude-sonnet-4-6
# Optional: swap the default Anthropic base URL
# export ANTHROPIC_BASE_URL=https://...
# Optional fallback model id (used by Recovery after 2 consecutive 529s)
# export FALLBACK_MODEL_ID=claude-haiku-4-5-20251001
mvn -q exec:java -Dexec.mainClass=com.hb.cc.springai.Main
```

```
springai: s20 port using Spring AI 1.1.8 — 27 Lead tools, skill registry, todo nudge, layered compaction, memory
Task directory: <workdir>/.tasks
Worktrees dir:  <workdir>/.worktrees
Scheduled jobs: <workdir>/.scheduled_tasks.json
Mailbox dir:    <workdir>/.mailboxes
Skills dir:     <workdir>/skills
Memory dir:     <workdir>/.memory
Type a question and hit enter. Type q to quit.

springai >> Set up a todo list and start work on the auth flow
```

## Design notes — Spring AI vs langchain4j

The Spring AI port keeps the **s20 design verbatim**; only the
adapter layer (model call, tool call) changes. The biggest
differences from the s20 langchain4j port:

1. **Tool callbacks are built on every call.** Spring AI's
   `ToolCallingChatOptions.Builder.toolCallbacks(...)` takes
   `List<ToolCallback>`. We keep a `Map<String, ToolHandler>` as
   the source of truth and convert it to a `List<ToolCallback>`
   on every call (see `AgentLoop#buildPrompt`). This keeps the
   dispatch map in one place.

2. **`FunctionToolCallback.builder` requires a typed lambda.**
   `FunctionToolCallback.<Map<String, Object>, String>builder(name,
   args -> handler.execute(args))` is the pattern — explicit
   generic parameters are required because the lambda body has
   no other type context to drive inference.

3. **Tool specifications are JSON, not `JsonObjectSchema`.** s20's
   langchain4j port uses `JsonObjectSchema.builder().addStringProperty(...)`
   etc.; the Spring AI port uses plain `Map<String, Object>` of
   JSON-Schema-shaped values, which is what Spring AI's
   `ToolDefinition.inputSchema(String)` consumes.

4. **No `ToolExecutionResultMessage` analogue.** Spring AI's
   `DefaultToolCallingManager` uses synthetic
   `UserMessage`s with a `[tool_result id=...]` prefix for the
   tool result blocks. We follow the same convention: the agent
   loop turns `AssistantMessage.ToolCall` entries into
   `UserMessage`-shaped tool results, and `Compactor` looks for
   that prefix to identify tool-result blocks during
   `microCompact`.

5. **No streaming in this port.** Spring AI's
   `StreamingChatModel` would give us partial-response UX, but
   the s20 port already wraps streaming in
   `StreamingToChatModelAdapter` to feed the sub-agent. The
   springai port uses the non-streaming `ChatModel` directly,
   matching the sub-agent's needs. (Adding streaming later is
   just a `ChatClient.builder().build().prompt().stream().content()`
   swap on the lead side.)

6. **`AnthropicApi` is required by `AnthropicChatModel.Builder`.**
   In langchain4j the model builder takes `apiKey()` directly; in
   Spring AI 1.1.8 the chat model builder only takes an
   `AnthropicApi` instance, so the API is built first with
   `AnthropicApi.builder().apiKey(...).baseUrl(...)...build()` and
   then handed to the chat model.

7. **The s20 `compact` short-circuit is preserved.** When the
   model calls `compact`, the loop's `executeRequests` calls
   the handler, appends a `[Compacted. Continue with summarized
   context.]` user message, and discards the rest of the batch.
   Same shape as s20, just ported to Spring AI's
   `AssistantMessage.ToolCall` (which carries `id`, `name`,
   `arguments`).

8. **The `Recovery` retry/fallback layer is unchanged.** s20's
   `withRetry` and `isPromptTooLongError` are ported 1:1 — they
   only look at exception messages, so they work with any chat
   model. The Spring AI `AnthropicChatModel` retry policy
   (`RetryUtils.DEFAULT_RETRY_TEMPLATE`) is left at its default;
   the s20 `Recovery` wrapper is the higher-level state machine.

9. **Todo nudge is unchanged.** The `roundsSinceTodo` counter
   and `<reminder>Update your todos.</reminder>` injection
   follow s20 exactly. The Spring AI port's
   `AgentLoop#injectTodoReminder` runs at the top of every
   iteration just like the langchain4j port.

10. **Memory uses Spring AI's `ChatModel` for side-queries.**
    The `Memory` class calls `model.call(new Prompt(...))` for
    relevance selection, extraction, and consolidation — the same
    non-streaming `ChatModel` the Lead uses. History is a raw
    `List` (matching the loop's convention); message text is
    extracted via `UserMessage.getText()` / `AssistantMessage.getText()`.

## Layered compaction (Spring AI flavor)

```
Each model turn:
  1. tool_result_budget (TODO) — persist large outputs to disk
  2. snip_compact(history)    — drop middle range if too long
  3. micro_compact(history)   — replace long-ago tool results
  4. if estimateSize > 50_000 → model-call summary replaces history
```

The Spring AI `Compactor` walks the message list and rewrites
old `UserMessage` tool-result blocks (the ones we appended with
the `[tool_result id=...]` prefix) in place. The result is a
shorter, model-callable history without changing any of the
surrounding `SystemMessage`/`UserMessage`/`AssistantMessage`
content.

## Try-it prompts

1. **Todo nudge**: `Run "echo hi" four times in a row` — after 3
   `bash` calls the loop injects a `<reminder>Update your todos.</reminder>`
   into the next model turn.
2. **Compact tool**: `Use compact to summarize what we've done so far.`
3. **Sub-agent (task)**: `Use the task tool to read pom.xml and report the JUnit version.`
4. **Skill loading**: `Load the 'superpowers' skill.` (requires a
   `skills/superpowers/SKILL.md` to exist in `<workdir>/skills/`).
5. **Edit + glob**: `Use glob to find all *.java files, then use edit_file to add a license header.`

## Test summary

| File | Tests |
|---|---|
| `RecoveryStateTest` | 2 |
| `RecoveryTest` | 6 |
| `CompactorTest` | 6 |
| `SkillRegistryTest` | 4 |
| `TodoTrackerTest` | 6 |
| `ToolsTest` | 8 |
| `BackgroundTasksTest` | 5 |
| `SystemPromptBuilderTest` | 2 |
| `MemoryTest` | 14 |
| **Total in springai package** | **53** |
| **Total across all packages** | **2632** |

## What's preserved / new / dropped vs s20 (langchain4j)

| Concept | s20 (langchain4j) | springai (this port) |
|---|---|---|
| `compact` Lead tool | yes | yes |
| `todo_write` Lead tool | yes | yes |
| `load_skill` Lead tool | yes | yes |
| `task` Lead tool (sub-agent) | yes | yes |
| `edit_file` / `glob` | yes | yes |
| `with_retry` (429/529) | yes | yes |
| `is_prompt_too_long_error` | yes | yes |
| `micro_compact` / `snip_compact` | yes | yes |
| Todo nudge (3 rounds) | yes | yes |
| Skills directory scan | yes | yes |
| 30-iteration sub-agent cap | yes | yes |
| Multi-model fallback (FALLBACK_MODEL_ID) | yes | yes |
| `compact` short-circuit | yes | yes |
| Memory (extract + consolidate) | yes | yes |
| Memory relevance selection (LLM + keyword) | yes | yes |
| Streaming chat | yes (`AnthropicStreamingChatModel`) | no (uses non-streaming `ChatModel`) |
| MCP plugin (s19) | yes | yes (MCPClient, MCPTools, McpRegistry, McpToolAssembler) |
| Cron scheduler (s14) | yes | yes (CronScheduler, CronJob, CronQueueProcessor) |
| Task graph (s12) | yes | yes (TaskStore, TaskTools) |
| Agent teams (s15–s17) | yes | yes (MessageBus, ProtocolTools, TeamTools, TeammateRunner) |
| Worktrees (s18) | yes | yes (WorktreeRegistry, WorktreeTools) |
| Background tasks (s13) | yes | yes |
