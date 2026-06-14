# s02: Tool Use — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / [langchain4j](https://docs.langchain4j.dev/) `1.16.2`,
mirroring the Python teaching example structure exactly — five tools, one
dispatch map, identical loop.

Package: `com.hb.cc.s02`

---

## Layout

```
pom.xml
src/main/java/com/hb/cc/s02/
  ├── Main.java         # REPL entry point (mirrors __main__)
  ├── AgentLoop.java    # The while(true) loop (unchanged from s01 in spirit)
  ├── Tools.java        # 5 tools + TOOL_HANDLERS dispatch map
  ├── ToolHandler.java  # Functional interface — one handler = one tool
  └── PathSafety.java   # safe_path() — workspace escape guard
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s02.*`) |
|---|---|
| `run_bash(command)` | `Tools.runBash(workdir, command)` |
| `run_read(path, limit)` | `Tools.runRead(workdir, path, limit)` |
| `run_write(path, content)` | `Tools.runWrite(workdir, path, content)` |
| `run_edit(path, old, new)` | `Tools.runEdit(workdir, path, oldText, newText)` |
| `run_glob(pattern)` | `Tools.runGlob(workdir, pattern)` |
| `safe_path(p)` | `PathSafety.safePath(workdir, p)` |
| `TOOLS = [ ... ]` | `Tools.specifications()` (List&lt;ToolSpecification&gt;) |
| `TOOL_HANDLERS = { ... }` | `Tools.handlers(workdir)` (Map&lt;String, ToolHandler&gt;) |
| `agent_loop(messages)` | `AgentLoop.run(history)` |
| `block.type == "tool_use"` | `FinishReason.TOOL_EXECUTION` |
| `TOOL_HANDLERS[block.name](**block.input)` | `handlers.get(req.name()).execute(args)` |

The only change vs s01, just like the Python version, is the tool execution
line — from a hard-coded `runBash(...)` to a dispatch lookup.

---

## Run

### Environment

```sh
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional — if you proxy through a gateway
export ANTHROPIC_BASE_URL=https://your-gateway.example.com
```

### Build & run

```sh
cd /Users/clufeng/Code/cc
mvn -q compile
mvn -q exec:java -Dexec.mainClass=com.hb.cc.s02.Main
```

Or run directly with the classpath:

```sh
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "target/classes:$(cat cp.txt)" com.hb.cc.s02.Main
```

---

## Try it

```
s02 >> Read the file pom.xml and tell me the project's main dependencies
s02 >> Create a file called hello.txt that contains "hi from java", then read it back
s02 >> Find all .java files in this directory
s02 >> Read both pom.xml and README.md, then create a summary file
```

Watch the yellow `> tool_name` lines — when does the model call a single tool,
and when does it batch several? Tool execution preserves the original order
the model returned, matching the Python teaching version.

---

## Notes on the langchain4j mapping

- The Anthropic Python SDK exposes `stop_reason == "tool_use"`; langchain4j
  normalises this to `FinishReason.TOOL_EXECUTION`.
- `ToolExecutionResultMessage.from(req, result)` is the equivalent of pushing
  a `{"type": "tool_result", "tool_use_id": block.id, "content": output}`
  block back as a `user` role message.
- Tool arguments arrive as a JSON string in `ToolExecutionRequest.arguments()`;
  we parse them with Jackson into `Map<String, Object>` so each
  `ToolHandler` reads them just like Python's `**block.input`.
- Compile with `-parameters` (already set in `pom.xml`) so parameter names
  survive — important if you later switch to the high-level `@Tool`-annotated
  API.
