# s09: Memory — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s09
adds a persistent, cross-session memory system with file storage, an
injected index, LLM-based selection, extraction, and consolidation.

Package: `com.hb.cc.s09`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s09.Main
src/main/java/com/hb/cc/s09/
  ├── Main.java            # REPL — builds Memory + Compactor
  ├── AgentLoop.java       # Loop. Memory-aware: index → load → compactor → extract+consolidate
  ├── Memory.java          # NEW — store, index, selection, extraction, consolidation
  ├── MemoryConfig.java    # NEW — record of constants + defaults(workdir) factory
  ├── Compactor.java       # (copied from s08, unchanged)
  ├── CompactorConfig.java # (copied from s08, unchanged)
  ├── Tools.java           # 6 tools (reduced from 9 — no compact/todo_write/load_skill)
  ├── Subagent.java        # (copied from s08)
  ├── Skill.java           # (copied from s08)
  ├── SkillRegistry.java   # (copied from s08)
  ├── TodoState.java       # (copied from s08)
  ├── Hooks.java           # (copied from s08)
  ├── HookRegistry.java    # (copied from s08)
  ├── Permission.java      # (copied from s08)
  ├── PathSafety.java      # (copied from s08)
  ├── ToolHandler.java     # (copied from s08)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s09/
  ├── MemoryTest.java          # 10 tests: storage, index, selection, extraction
  ├── AgentLoopTest.java       # 8 tests (1 new memory-injection, 1 obsolete removed)
  ├── CompactorTest.java       # 13 tests (copied from s08)
  ├── ToolsTest.java           # 18 tests (copied from s08)
  ├── SubagentTest.java        # 5 tests (copied from s08)
  ├── SkillRegistryTest.java   # 10 tests (copied from s08)
  ├── TodoStateTest.java       # 10 tests (copied from s08)
  ├── HookRegistryTest.java    # 8 tests (copied from s08)
  ├── PermissionTest.java      # 13 tests (copied from s08)
  └── PathSafetyTest.java      # 4 tests (copied from s08)
docs/superpowers/plans/2026-06-16-s09-memory.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s09.*`) |
|---|---|
| `.memory/` directory + `MEMORY.md` index | `MemoryConfig.memoryDir` |
| `write_memory_file(name, type, description, body)` | `Memory.writeMemory(...)` |
| `_rebuild_index()` | `Memory.writeMemory` triggers it automatically |
| `read_memory_index()` | `Memory.readIndex()` |
| `read_memory_file(filename)` | `Memory.readContent(filename)` |
| `list_memory_files()` | `Memory.listAll()` (returns `List<MemoryEntry>`) |
| `select_relevant_memories(messages, max_items=5)` | `Memory.selectRelevant(messages)` (max 5) |
| `load_memories(messages)` | `Memory.loadMemories(messages)` |
| `extract_memories(messages)` | `Memory.extract(messages)` (returns count) |
| `consolidate_memories()` | `Memory.consolidate()` |
| `MEMORY_TYPES = ["user", "feedback", "project", "reference"]` | `Memory.MEMORY_TYPES` (Set) |
| `CONSOLIDATE_THRESHOLD = 10` | `MemoryConfig.consolidateThreshold` (default 10) |
| `build_system()` includes `memories_section` | `AgentLoop.rebuildSystemWithMemory(base)` |
| `if response.stop_reason != "tool_use": extract_memories(pre_compress); consolidate_memories()` | Same — `run` calls `memory.extract(preCompress)` + `memory.consolidate()` |

The agent loop is structurally identical to s08. The only new lines
in `run` are the memory injection at the start and the
extract+consolidate block at the end (the compactor call is
unchanged from s08).

---

## Three subsystems — Spec

| Subsystem | Operation | Cost |
|---|---|---|
| **Storage** | `.memory/MEMORY.md` index + `.memory/<slug>.md` files. YAML frontmatter. | 0 API calls |
| **Loading** | `readIndex()` injected into SYSTEM. `selectRelevant` runs an LLM side-query (capped at 5). Fallback: keyword match. | 1 API call per turn |
| **Writing** | `extract` runs after each turn (stop_reason != tool_use). LLM extracts `{name, type, description, body}`. Existing memories checked for dedup. | 1 API call per turn |
| **Consolidation** | `consolidate` runs after extraction. Triggered when file count >= 10. LLM merges duplicates, prunes stale, returns consolidated list. | 1 API call (low frequency) |

The four memory types are encoded as `Set.of("user", "feedback", "project", "reference")`. The frontmatter parser is a small line-based implementation (no jackson-yaml).

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s09.Main)
```

## Try it

```
s09 >> I prefer using tabs for indentation, not spaces. Remember that.
   ... after the turn ends ...
   [Memory: extracted 1 new memories]

s09 >> Create a test file
   ... (next turn reads the memory and uses tabs)

s09 >> What did I tell you about my preferences?
   ... (loads the user-preference-tabs memory)

s09 >> I also prefer single quotes over double quotes.
   [Memory: extracted 1 new memories]
   ... (the .memory/ directory now has 2 files; MEMORY.md lists both)
```

After enough turns that the file count hits 10, `consolidate()` runs in the background and dedupes/merges the memories.

---

## Notes on the design

- **File-based storage, not embedded DB** — the teaching example uses `.memory/MEMORY.md` + individual `.md` files. CC's real implementation uses the same approach but with multi-source directories, file locks, and async prefetch. The teaching version keeps it simple.

- **Two-level loading** — the index (cheap, always in SYSTEM) plus on-demand content loading (per-turn, side-query + keyword fallback). CC's real implementation uses prompt-cache-friendly byte-identical injections; the teaching version doesn't.

- **No new dependencies** — the frontmatter parser is a small line-based implementation (no jackson-yaml). The test JSON parser uses Jackson's `ObjectMapper.readValue` (already on classpath).

- **The `compact`/`todo_write`/`load_skill` tools are dropped** in s09 to focus on memory. The Python teaching version has the same simplification ("to focus on memory"). Re-add them in s10+ as the curriculum continues.

- **Streaming vs non-streaming split** — main loop uses `AnthropicStreamingChatModel`; Memory (and Compactor L4) use a separate non-streaming `AnthropicChatModel`. `StreamingChatModel` and `ChatModel` are separate interfaces in langchain4j 1.16.
