# s10: System Prompt — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s10
focuses on prompt assembly — split the hardcoded `SYSTEM` into
sections, assemble at runtime based on real state, cache the result.

Package: `com.hb.cc.s10`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s10.Main
src/main/java/com/hb/cc/s10/
  ├── Main.java            # REPL — builds SystemPromptBuilder + 3-tool dispatch
  ├── AgentLoop.java       # Loop. Builds context + calls promptBuilder.get(context) per turn
  ├── SystemPromptBuilder.java # NEW — sections, assemble, get-cached, buildContext
  ├── Tools.java           # 3 tools (bash, read_file, write_file) — minimal s10 scope
  ├── PathSafety.java      # (copied from s09)
  ├── ToolHandler.java     # (copied from s09)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s10/
  ├── SystemPromptBuilderTest.java # 10 tests: assemble, get-cache, buildContext
  ├── ToolsTest.java              # 10 tests: 3 tools + dispatch
  └── PathSafetyTest.java         # 4 tests (copied from s09)
docs/superpowers/plans/2026-06-18-s10-system-prompt.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s10.*`) |
|---|---|
| `PROMPT_SECTIONS = {...}` | `new SystemPromptBuilder(Map<String, String>)` |
| `assemble_system_prompt(context)` | `SystemPromptBuilder.assemble(Map<String, Object>)` |
| `get_system_prompt(context)` (with `_last_context_key` / `_last_prompt` cache) | `SystemPromptBuilder.get(Map<String, Object>)` |
| `json.dumps(context, sort_keys=True)` for the cache key | `ObjectMapper.writeValueAsString` with `ORDER_MAP_ENTRIES_BY_KEYS` (deterministic) |
| `update_context(context, messages)` | `SystemPromptBuilder.buildContext(workdir, enabledTools, memoryIndex)` |
| `if MEMORY_INDEX.exists(): content = ... .strip()` | same — `readMemoriesIfPresent` returns `""` if file is missing or empty |
| `agent_loop(messages, context): system = get_system_prompt(context)` | `AgentLoop.run`: at each turn, `context = buildContext(...); system = promptBuilder.get(context);` |

The agent loop is structurally identical to s09 — only the
`system` variable is now assembled at runtime instead of being a
constructor-injected field.

---

## Four sections — Spec

| Section | Always? | Source |
|---|---|---|
| `identity` | yes | constructor-injected string |
| `tools` | yes | constructed from `context["enabled_tools"]` (comma-joined) |
| `workspace` | yes | constructed from `context["workspace"]` |
| `memory` | on-demand | loaded only when `context["memories"]` is non-blank |

Template strings may contain `%s` placeholders. The `tools` section
gets the comma-joined list of enabled tool names. The `workspace`
section gets the workspace path. The `memory` section (when included)
gets the memory index content.

The `assemble` method joins the loaded sections with `\n\n`. The
`get` method wraps `assemble` with a deterministic cache keyed on
`ObjectMapper.writeValueAsString(context)` (sort_keys=true).

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s10.Main)
```

## Try it

```
s10 >> Read the file README.md
   ... (the system prompt has 3 sections: identity, tools, workspace)
   > read_file
   ... (the agent sees the file contents)

s10 >> (create a memory file)
   > write_file: .memory/MEMORY.md
   - [test](test.md) — a test memory
   (next turn: the memory section appears in the system prompt)
```

---

## Notes on the design

- **No new dependencies** — `SystemPromptBuilder` is a plain Java class. The cache key uses Jackson's `ObjectMapper` (already on classpath from s09's Memory class).

- **Deterministic cache key** — `ObjectMapper` with `ORDER_MAP_ENTRIES_BY_KEYS=true` produces a stable string serialization across runs. The Python teaching example uses `json.dumps` with `sort_keys=True` for the same reason. Java doesn't have `hash()` randomization like Python, but `ObjectMapper.writeValueAsString` is the natural port.

- **Section template format** — section strings may contain `%s` placeholders, which `assemble` substitutes with the relevant context value (`tools` → enabled_tools joined, `workspace` → path, `memory` → memory index content). The Python teaching example uses f-strings instead, but the Java port uses `String.format` for the same effect.

- **On-demand vs always** — the `memory` section is the only one that's conditional. `identity`, `tools`, and `workspace` are always included. CC's real implementation has ~20 sections with various gates; the teaching version simplifies to 4.

- **Per-process cache only** — the cache short-circuits redundant string assembly within one process. CC's three-layer cache (lodash memoize, section registry, API-level prompt cache) is out of scope.
