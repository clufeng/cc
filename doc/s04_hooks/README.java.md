# s04: Hooks — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s04 moves
the s03 permission logic off the agent loop and onto a hook system. The loop
only calls `hookRegistry.triggerPreToolUse(name, args)` / `triggerPostToolUse`
/ `triggerStop` / `triggerUserPromptSubmit` — every other concern lives in a
hook callback.

Package: `com.hb.cc.s04`

---

## Layout

```
pom.xml                                          # mainClass = com.hb.cc.s04.Main
src/main/java/com/hb/cc/s04/
  ├── Main.java            # REPL — registers the four default hooks
  ├── AgentLoop.java       # Loop. Replaces s03's permission.check() with hooks
  ├── Hooks.java           # NEW — Event enum + 4 typed hook interfaces
  ├── HookRegistry.java    # NEW — register/trigger
  ├── Permission.java      # Reworked: implements Hooks.PreToolUseHook
  ├── Tools.java           # 5 tools (copied from s03)
  ├── PathSafety.java      # safe_path (copied from s03)
  ├── ToolHandler.java     # Functional interface (copied from s03)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s04/
  ├── HookRegistryTest.java   # 8 tests: register, trigger, ordering, isolation
  ├── AgentLoopTest.java      # 4 tests: streaming + hook denial + post + stop-continue
  ├── PermissionTest.java     # 13 tests (copied from s03)
  ├── ToolsTest.java          # 14 tests (copied from s03)
  └── PathSafetyTest.java     # 4 tests (copied from s03)
docs/superpowers/plans/2026-06-14-s04-hooks.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s04.*`) |
|---|---|
| `HOOKS = {"UserPromptSubmit": [], ...}` | `new HookRegistry()` |
| `register_hook(event, callback)` | `hooks.register(Hooks.Event.X, hook)` |
| `trigger_hooks(event, *args)` (first non-None wins) | four typed methods: `triggerPreToolUse`, `triggerPostToolUse`, `triggerUserPromptSubmit`, `triggerStop` |
| `UserPromptSubmitHook(query)` | `Hooks.UserPromptSubmitHook.onSubmit(query)` |
| `PreToolUseHook(block)` (returns "blocked" string) | `Hooks.PreToolUseHook.beforeTool(name, args)` |
| `PostToolUseHook(block, output)` | `Hooks.PostToolUseHook.afterTool(name, args, output)` |
| `StopHook(messages)` (returns "force continue" string) | `Hooks.StopHook.beforeStop(history)` |
| `permission_hook` | `Permission` class now `implements Hooks.PreToolUseHook` |
| `if not check_permission(block): ...` | `if (hooks.triggerPreToolUse(name, args) != null) ...` |
| `trigger_hooks("Stop", messages)` (force-continue) | `if (hooks.triggerStop(history) != null) { history.add(UserMessage.from(msg)); continue; }` |
| `if not trigger_hooks("UserPromptSubmit", q)` | `hooks.triggerUserPromptSubmit(q)` (void) |

The only changes in the loop are exactly four call sites:

```java
// before tool execution
String blocked = hooks.triggerPreToolUse(req.name(), args);
if (blocked != null) { /* denial path */ }

// after successful tool execution
hooks.triggerPostToolUse(req.name(), args, output);

// before exit
String cont = hooks.triggerStop(history);
if (cont != null) { history.add(UserMessage.from(cont)); continue; }

// in Main, after reading stdin
hooks.triggerUserPromptSubmit(query);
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
# (defaults to com.hb.cc.s04.Main — pom.xml is wired)
```

## Try it

```
s04 >> Read the file pom.xml
   [HOOK] UserPromptSubmit: "Read the file pom.xml"      <- UserPromptSubmit hook fires
   [HOOK] read_file({path=pom.xml})                       <- PreToolUse log hook fires
   > read_file
   ... (pom contents stream) ...
   [HOOK] Stop: session used 1 tool calls                 <- Stop hook fires
   (model summary)

s04 >> write a file to /etc/something
   [HOOK] UserPromptSubmit: "write a file to /etc/something"
   [HOOK] write_file({path=/etc/something, content=...})
   > write_file
   ⚠  Writing outside workspace
      Tool: write_file({"path": "/etc/something", ...})
      Allow? [y/N] n
   blocked by test hook                                     <- PreToolUse hook blocked
   ... (model adjusts)
```

## Default hooks registered by `Main.buildDefaultHooks()`

| Event | Hook | Effect |
|---|---|---|
| `UserPromptSubmit` | `context_inject_hook` | print `[HOOK] UserPromptSubmit: "..."` |
| `PreToolUse` | `log_hook` | print `[HOOK] <name>(<args>)` |
| `PreToolUse` | `Permission.beforeTool` | s03 three-gate pipeline, now as a hook |
| `PostToolUse` | `large_output_hook` | warn when output > 100k chars |
| `Stop` | `summary_hook` | print `[HOOK] Stop: session used N tool calls` |

## Notes on the design

- **No reflection** in the hook registry. Each event has its own typed
  `List<Hooks.XxxHook>` field, and the `register` method `instanceof`-casts
  the hook to the right type. Fail-fast on misuse.
- **First non-null wins** for `PreToolUse` and `Stop` — matches the
  Python teaching example exactly. Void hooks (UserPromptSubmit, PostToolUse)
  are fire-and-forget.
- **Permission is dual-purpose**: still a class with a public `check(name, args)`
  method (for s03-style direct callers) AND a `Hooks.PreToolUseHook`
  implementation (for s04 hook-based callers). The two paths share the
  same `check` logic — no behavioural divergence.
- **Stop hook short-circuit**: a Stop hook that always returns non-null
  would loop forever. The `stopHookForcesContinuation` test demonstrates
  the one-shot pattern (return non-null the first time, null after).
