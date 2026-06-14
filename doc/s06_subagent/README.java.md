# s06: Subagent — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s06 adds a
seventh tool `task` that spawns a sub-agent with a fresh `messages[]` list.
The sub-agent runs its own loop (5 tools, no recursion) and returns only the
final text summary to the parent.

Package: `com.hb.cc.s06`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s06.Main
src/main/java/com/hb/cc/s06/
  ├── Main.java            # REPL — builds Subagent, registers default hooks
  ├── AgentLoop.java       # Loop. Unchanged — `task` dispatches like any tool
  ├── Subagent.java        # NEW — own loop with fresh messages[], safety limit
  ├── Tools.java           # 7 tools (6 from s05 + new task) + subSpecifications()
  ├── TodoState.java       # (copied from s05)
  ├── Hooks.java           # (copied from s05)
  ├── HookRegistry.java    # (copied from s05)
  ├── Permission.java      # (copied from s05)
  ├── PathSafety.java      # (copied from s05)
  ├── ToolHandler.java     # (copied from s05)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s06/
  ├── SubagentTest.java       # 5 tests: fresh messages, final text, tool exec,
  │                          #          safety limit, fallback
  ├── AgentLoopTest.java      # 7 tests (6 from s05 + 1 new parent-task integration)
  ├── ToolsTest.java          # 16 tests (copied from s05)
  ├── TodoStateTest.java      # 10 tests (copied from s05)
  ├── HookRegistryTest.java   # 8 tests (copied from s05)
  ├── PermissionTest.java     # 13 tests (copied from s05)
  └── PathSafetyTest.java     # 4 tests (copied from s05)
docs/superpowers/plans/2026-06-14-s06-subagent.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s06.*`) |
|---|---|
| `SUB_TOOLS` (5 tools, no `task`) | `Tools.subSpecifications()` |
| `SUB_HANDLERS` | `Tools.handlers(workdir, todoState)` (5 base tools only) |
| `SUB_SYSTEM` (sub-agent's system prompt) | `Subagent` constructor's `subSystem` arg |
| `spawn_subagent(description)` | `Subagent.run(String)` |
| `extract_text(content)` | inline in `Subagent.run` (walks backwards for last assistant text) |
| `for _ in range(30): ...` safety limit | `Subagent.MAX_TURNS = 30` |
| `TOOLS.append({"name": "task", ...})` | `Tools.specifications()` includes `task` |
| `TOOL_HANDLERS["task"] = spawn_subagent` | `Tools.handlers(workdir, todoState, subagent)` |
| `[Subagent spawned]` / `[Subagent done]` | same, in `Subagent.run` |
| `if block.type == "tool_use": trigger_hooks("PreToolUse", block)` | same — sub-agent's tool calls are hook-gated |

The agent loop itself is **completely unchanged**. `task` is just another
tool in the dispatch map.

---

## Three design points the s06 design must satisfy

| Design point | How s06 satisfies it |
|---|---|
| Context isolation | `Subagent.run` builds `new ArrayList<>()` of history, seeded with only `UserMessage.from(description)`. The parent never sees the sub-agent's intermediate turns. |
| No recursion | `Tools.subSpecifications()` returns the first 5 entries of the parent's spec list — no `task`, no `todo_write`. |
| Hooks still apply | The sub-agent's `run` method calls `hooks.triggerPreToolUse(name, args)` and `hooks.triggerPostToolUse(...)` on every tool call. Context isolation does NOT bypass permission checks. |

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s06.Main — pom.xml is wired)
```

## Try it

```
s06 >> Use a subtask to find what testing framework this project uses
   [Subagent spawned]
     [sub] read_file: pom.xml
     [sub] read_file: pom.xml
   [Subagent done]
   The project uses JUnit Jupiter 5.11.3 with Maven Surefire 3.5.
   ... (parent loop continues from the summary, never seeing the sub-agent's intermediate turns) ...
```

```
s06 >> Use the task tool to read all .java files in src/main and summarise
   [Subagent spawned]
     [sub] glob: **/*.java
     [sub] read_file: Tools.java
     ... (many more tool calls in the sub-agent) ...
   [Subagent done]
   The src/main tree has 5 files: Main.java, AgentLoop.java, ...
```

```
s06 >> (parent tries to delegate write access)
   [Subagent spawned]
     [sub] write_file: ...
   ⛔ Permission denied by Permission pipeline
   [Subagent done]
   ... (sub-agent's write was blocked, summary reflects denial) ...
```

The last example demonstrates that the sub-agent's `PreToolUse` hooks still fire — context isolation does not mean permission isolation.

---

## Notes on the design

- **`Subagent` is constructor-injected** — model, system prompt, tool specs, handlers, hooks. This keeps the class focused and makes tests trivial: just pass stub `StreamingChatModel` instances.
- **No reflection** — `Subagent.run` is a plain method, no `Object...` varargs, no Class<T> generics.
- **Safety limit is `MAX_TURNS = 30`** as a `public static final` constant so tests can reference it.
- **Sub-agent's tools are exactly the 5 base tools** — `Tools.subSpecifications()` uses `all.subList(0, 5)` because the parent's `specifications()` returns bash/read/write/edit/glob/todo_write/task in that order. Pulling the first 5 is cleaner than re-listing them.
- **Streaming printer is reused** — the sub-agent uses the same `StreamingPrinter` as the parent, so its thinking renders dimmed too.
- **Hooks shared by reference** — the sub-agent's `HookRegistry` is the same instance as the parent's, so registering a hook in `Main` automatically applies to sub-agent calls.
