# s05: TodoWrite — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s05 adds a
sixth tool `todo_write` for the agent to plan its work, plus a nag reminder
that injects a `<reminder>` after 3 consecutive turns without a todo update.

Package: `com.hb.cc.s05`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s05.Main
src/main/java/com/hb/cc/s05/
  ├── Main.java            # REPL — builds TodoState, registers default hooks
  ├── AgentLoop.java       # Loop. Adds roundsSinceTodo counter + reminder injection
  ├── TodoState.java       # NEW — in-memory list, normalize, render
  ├── Tools.java           # 6 tools (5 from s04 + new todo_write)
  ├── Hooks.java           # (copied from s04)
  ├── HookRegistry.java    # (copied from s04)
  ├── Permission.java      # (copied from s04, implements PreToolUseHook)
  ├── PathSafety.java      # (copied from s04)
  ├── ToolHandler.java     # (copied from s04)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s05/
  ├── TodoStateTest.java   # 10 tests: update, normalize, render
  ├── ToolsTest.java       # 16 tests (14 from s04 + 2 new runTodoWrite)
  ├── AgentLoopTest.java   # 6 tests (4 from s04 + 2 new nag-counter)
  ├── HookRegistryTest.java  # (copied from s04, 8 tests)
  ├── PermissionTest.java    # (copied from s04, 13 tests)
  └── PathSafetyTest.java    # (copied from s04, 4 tests)
docs/superpowers/plans/2026-06-14-s05-todo-write.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s05.*`) |
|---|---|
| `CURRENT_TODOS: list[dict]` | `TodoState.current : List<Todo>` |
| `_normalize_todos(todos)` | `TodoState.normalize(Object) -> Optional<List<Todo>>` |
| `run_todo_write(todos)` | `Tools.runTodoWrite(TodoState, Object) -> String` |
| `TOOLS` (6th entry) | `Tools.specifications()` includes `todo_write` |
| `TOOL_HANDLERS["todo_write"]` | `Tools.handlers(workdir, todoState)` |
| `rounds_since_todo = 0` | `AgentLoop.roundsSinceTodo` field |
| `if rounds_since_todo >= 3: inject <reminder>` | `AgentLoop.run()` start of each turn |
| `if block.name == "todo_write": rounds_since_todo = 0` | `AgentLoop.run()` after each tool call |
| `SYSTEM += "use todo_write to plan your steps"` | `Main` builds the system prompt with the same guidance |

The only changes vs s04 in the loop are:

```java
// start of each turn
if (roundsSinceTodo >= 3) {
    history.add(UserMessage.from("<reminder>Update your todos.</reminder>"));
    roundsSinceTodo = 0;
}

// after each model response
roundsSinceTodo++;
if (aiMessage.hasToolExecutionRequests()) {
    for (var req : aiMessage.toolExecutionRequests()) {
        if ("todo_write".equals(req.name())) { roundsSinceTodo = 0; break; }
    }
}
```

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s05.Main — pom.xml is wired)
```

## Try it

```
s05 >> Refactor s05_todo_write/example/hello.py: add type hints, docstrings, and a main guard
   [HOOK] UserPromptSubmit: "Refactor..."
   > todo_write
   ## Current Tasks
     [ ] add type hints
     [ ] add docstrings
     [ ] add main guard
   ... (model picks one, marks in_progress, executes) ...
   ... (after 3 turns without todo_write, the loop injects a <reminder>) ...
   [HOOK] Stop: session used N tool calls
```

```
s05 >> delete all .pyc files
   > bash
   ⚠  Potentially destructive command
      Tool: bash({"command": "rm -i *.pyc"})
      Allow? [y/N] n
   ... (denial via PreToolUse Permission hook) ...
```

## Notes on the design

- **`TodoState` is owned by `Main`** and passed to both `Tools.handlers(workdir, todoState)` and `AgentLoop` (indirectly, via the handlers map). The state is in-memory only — process restart clears it (mirrors the Python `CURRENT_TODOS` global).
- **Nag counter semantics match Python** — the counter increments on every turn, regardless of whether the model returns `TOOL_EXECUTION` or `STOP`. A `todo_write` call resets it to 0 immediately.
- **NAG_THRESHOLD = 3** is a `private static final` so tests and production can't disagree.
- **The reminder message is a constant** — `AgentLoop.NAG_REMINDER_TEXT` — so tests can grep for the exact string in `seenRequests`.
- **No reflection** — `Tools.runTodoWrite` takes the raw `Object` from the JSON tool args and calls `TodoState.normalize` to parse. This avoids the langchain4j schema generation complexity for an array-of-objects parameter.
