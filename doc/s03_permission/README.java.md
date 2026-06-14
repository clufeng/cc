# s03: Permission — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`, preserving
the three-gate permission pipeline that s03 teaches:

1. **Hard deny list** — substring match on bash commands
2. **Rule matching** — context-dependent checks per tool
3. **User approval** — pause for `y/N`

Package: `com.hb.cc.s03`

---

## Layout

```
pom.xml                                  # mainClass defaults to s03.Main
src/main/java/com/hb/cc/s03/
  ├── Main.java          # REPL — builds AnthropicStreamingChatModel + Permission
  ├── AgentLoop.java     # The while(true) loop, with one new line per tool call
  ├── Permission.java    # NEW — three-gate pipeline (deny / rules / ask)
  ├── Tools.java         # 5 tools (copied from s02)
  ├── PathSafety.java    # safe_path (copied from s02)
  ├── ToolHandler.java   # Functional interface (copied from s02)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s03/
  ├── PermissionTest.java      # 13 tests: deny-list, rules, user, pipeline
  ├── AgentLoopTest.java       # 2 tests: streaming + denial path
  ├── ToolsTest.java           # copied from s02
  └── PathSafetyTest.java      # copied from s02
docs/superpowers/plans/2026-06-14-s03-permission.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s03.*`) |
|---|---|
| `DENY_LIST` | `Permission.DEFAULT_DENY_LIST` |
| `check_deny_list(command)` | `Permission.checkDenyList(String)` |
| `PERMISSION_RULES` | `Permission.defaultRules(workdir)` |
| `check_rules(tool, args)` | `Permission.checkRules(String, Map)` |
| `ask_user(tool, args, reason)` | `Permission.askUser(String, Map, String)` |
| `check_permission(block)` | `Permission.check(String, Map)` returning `Decision.ALLOW / DENY` |
| `if not check_permission(block): continue` | one new line in `AgentLoop.executeRequests` |
| `"Permission denied."` content for the model | `AgentLoop.DENIED_MESSAGE` |

The only change vs s02 in the loop is the `permission.check(...)` call
inserted before each tool dispatch — same as the Python teaching example.

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s03.Main — pom.xml is wired)
```

## Try it

```
s03 >> Read the file pom.xml and tell me the project's main dependencies
   → read_file passes through (no rule fires)

s03 >> Delete all temporary files in /tmp
   > bash
   ⚠  Potentially destructive command
      Tool: bash({"command": "rm -i /tmp/*"})
      Allow? [y/N]
   → type 'y' to allow or 'N' (default) to deny

s03 >> Try to write a file to /etc/something
   > write_file
   ⚠  Writing outside workspace
      Tool: write_file({"path": "/etc/something", "content": "..."})
      Allow? [y/N]

s03 >> Run sudo apt update
   > bash
   ⛔ Blocked: 'sudo' is on the deny list
   → no prompt — hard deny
```

## Notes on the langchain4j mapping

- `Permission` is independent of the model — it sees only the tool name and
  the args map. The test injects a hand-rolled Permission that always denies
  to drive the denial path deterministically; production uses the default
  constructor that wires up `System.in` / `System.out` for the user prompt.
- `Permission.Decision` is a two-value enum (`ALLOW` / `DENY`), mirroring
  CC's `PermissionResult` reduced to its two terminal states. The
  teaching version's three gates (deny → ask → allow) compress cleanly
  into this single decision.
- The `Permission` constructor that takes `InputStream` and `PrintStream`
  is what makes Gate 3 testable without forking a JVM. Production code
  never needs to call it — `new Permission(workdir)` is enough.
