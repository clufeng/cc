# cc — Claude Code Internals (Java)

Java/Maven teaching stations s01–s20, each focusing on one
Claude Code mechanism. The `com.hb.cc.springai` package is a
Spring AI 1.1.8 port of the s20 comprehensive agent.

```
s01  Agent loop      s08  Context compaction
s02  Tool use        s09  Memory
s03  Permission      s10  System prompt
s04  Hooks           s11  Error recovery
s05  Todo write      s12  Task system
s06  Sub-agent       s13  Background tasks
s07  Skill loading   s14  Cron scheduler
                         s15  Agent teams
                         s16  Team protocols
                         s17  Autonomous agents
                         s18  Worktree isolation
                         s19  MCP plugin
                         s20  Comprehensive (all of the above)
                      springai  Spring AI 1.1.8 port of s20
```

Each station is a minimal, runnable harness that implements one
concept in isolation. s20 wires everything together.

## Build & Test

```sh
cd /Users/clufeng/Code/cc
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test
```

Expected: `Tests run: 2618, Failures: 0, Errors: 0, Skipped: 0`
(2579 from s01–s20 langchain4j + 39 from the springai package).

## Run a teaching station

```sh
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6

# s20 comprehensive agent (default, all features wired)
mvn -q exec:java

# or any s01–s19 station
mvn -q exec:java -Dexec.mainClass=com.hb.cc.s06.Main
```

## Teaching stations

| Station | Concept | Key files |
|---|---|---|
| **s01** | Agent loop — read input, call model, dispatch tools, loop | `AgentLoop.java`, `Main.java`, `Tools.java` |
| **s02** | Tool use — `bash`, `read_file`, `write_file` handlers | `Tools.java`, `ToolHandler.java` |
| **s03** | Permission system — allow/deny per tool, prompt on first use | `Permission.java`, `Tools.java` |
| **s04** | Hooks — `PreToolUse` / `PostToolUse` interceptors | `HookRegistry.java`, `Hooks.java` |
| **s05** | Todo write — in-memory todo list, `todo_write` tool | `TodoState.java`, `Tools.java` |
| **s06** | Sub-agent — one-shot sub-agent with limited tools | `Subagent.java`, `Tools.java` |
| **s07** | Skill loading — scan `<workdir>/skills/<name>/SKILL.md` | `SkillRegistry.java`, `Skill.java` |
| **s08** | Context compaction — `Compactor`, layered size control | `Compactor.java`, `CompactorConfig.java` |
| **s09** | Memory — file-backed conversation memory | `Memory.java`, `MemoryConfig.java` |
| **s10** | System prompt — section-based prompt assembler | `SystemPromptBuilder.java` |
| **s11** | Error recovery — `RecoveryState`, reactive compaction | `RecoveryState.java`, `RetryPolicy.java`, `ReactiveCompact.java` |
| **s12** | Task system — persistent task board under `.tasks/` | `Task.java`, `TaskStore.java`, `TaskTools.java` |
| **s13** | Background tasks — daemon-thread dispatch | `BackgroundTask.java`, `BackgroundTasks.java` |
| **s14** | Cron scheduler — persistent jobs in `.scheduled_tasks.json` | `CronScheduler.java`, `CronJob.java`, `CronExpr.java` |
| **s15** | Agent teams — spawn teammates, send messages | `MessageBus.java`, `TeamTools.java`, `TeammateRunner.java` |
| **s16** | Team protocols — request/response correlation | `ProtocolState.java`, `ProtocolRegistry.java`, `ProtocolTools.java` |
| **s17** | Autonomous agents — idle-poll loop for background agents | `AutonomousAgent.java`, `TeammateRunner.java` |
| **s18** | Worktree isolation — git worktrees under `.worktrees/` | `WorktreeRegistry.java`, `WorktreeTools.java`, `WorktreeEvent.java` |
| **s19** | MCP plugin — connect to MCP servers via stdio | `MCPClient.java`, `MCPTools.java`, `McpRegistry.java`, `McpToolAssembler.java` |
| **s20** | Comprehensive — all s01–s19 wired together | `Compactor.java`, `Recovery.java`, `TodoTracker.java`, `SkillRegistry.java`, `SubAgent.java`, `AgentLoop.java` |
| **springai** | Spring AI 1.1.8 port of s20 | same file names under `com.hb.cc.springai` |

## s20 highlights

### Layered compaction

```
Each model turn:
  1. tool_result_budget  → persist large outputs to disk
  2. snip_compact        → drop middle range if too long
  3. micro_compact       → replace long-ago tool results
  4. estimateSize > 50_000 → model-call summary replaces history
```

### Recovery (retry + fallback)

- 3-attempt retry on HTTP 429 / 529
- 2 consecutive 529s → swap to `FALLBACK_MODEL_ID`
- `isPromptTooLongError` triggers reactive compaction

### Todo nudge

After 3 tool dispatches without a `todo_write`, the loop injects:
```
<reminder>Update your todos.</reminder>
```

### Skill loading

Scans `<workdir>/skills/<name>/SKILL.md` — the skill content is
injected into the system prompt when loaded.

### Sub-agent (`task` tool)

One-shot agent with 5 fixed sub-tools (bash, read, write, edit,
glob), a 30-iteration cap, and a fresh model call per invocation.

## Spring AI port

`com.hb.cc.springai` is a parallel implementation of the s20 design
using Spring AI 1.1.8 instead of langchain4j. The tool dispatch
model (`Map<String, ToolHandler>`) and the s20 loop logic are
preserved verbatim — only the adapter layer changes:

- Spring AI `FunctionToolCallback` at the call boundary
- Plain `Map<String, Object>` JSON Schema for tool specs
- `AnthropicApi` instance required before `AnthropicChatModel.Builder`
- No streaming (uses non-streaming `ChatModel`)

See [`doc/s20_springai/README.java.md`](doc/s20_springai/README.java.md)
for the full design notes.

## Project layout

```
cc/
├── pom.xml                           # Maven build (Java 17)
├── src/main/java/com/hb/cc/
│   ├── s01/ … s20/                  # One teaching station per package
│   └── springai/                    # Spring AI 1.1.8 port of s20
├── src/test/java/com/hb/cc/         # One test class per teaching station
└── doc/
    ├── s01_agent_loop/ … s20_comprehensive/  # Station READMEs
    ├── s20_springai/                # Spring AI port design notes
    └── superpowers/                 # Example skill
```

## Try-it prompts (s20)

1. **Todo nudge**: `Run "echo hi" four times in a row` — after 3
   rounds the loop injects a todo reminder.
2. **Compact**: `Use compact to summarize what we've done so far.`
3. **Sub-agent**: `Use the task tool to read pom.xml and report the JUnit version.`
4. **Skill loading**: `Load the 'superpowers' skill.`
   (requires `skills/superpowers/SKILL.md` to exist in `<workdir>/`)
5. **Edit + glob**: `Use glob to find all *.java files, then use
   edit_file to add a license header.`
6. **Spawn teammate**: `Spawn a teammate, give it a task, then check the inbox.`
7. **MCP**: `Connect to a docs MCP server, then search for "auth".`

## Dependencies

| Library | Version | Used by |
|---|---|---|
| langchain4j-anthropic | 1.16.2 | s01–s20 packages |
| spring-ai-anthropic | 1.1.8 | springai package |
| spring-ai-commons / model / client-chat | 1.1.8 | springai package |
| jackson-databind | 2.21.0 | JSON tool arguments |
| junit-jupiter | 5.11.3 | tests |