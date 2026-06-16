# s08: Context Compact — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s08 adds
a four-layer context-compaction pipeline that runs before every LLM call,
plus a `compact` tool the model can invoke directly.

Package: `com.hb.cc.s08`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s08.Main
src/main/java/com/hb/cc/s08/
  ├── Main.java            # REPL — builds Compactor + all sub-systems
  ├── AgentLoop.java       # Loop. Compactor-aware: preProcess + compactIfNeeded + reactive
  ├── Compactor.java       # NEW — the four layers + reactive + transcript persistence
  ├── CompactorConfig.java # NEW — record of constants + defaults(workdir) factory
  ├── Tools.java           # 9 tools (8 from s07 + new compact)
  ├── Subagent.java        # (copied from s07)
  ├── Skill.java           # (copied from s07)
  ├── SkillRegistry.java   # (copied from s07)
  ├── TodoState.java       # (copied from s07)
  ├── Hooks.java           # (copied from s07)
  ├── HookRegistry.java    # (copied from s07)
  ├── Permission.java      # (copied from s07)
  ├── PathSafety.java      # (copied from s07)
  ├── ToolHandler.java     # (copied from s07)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s08/
  ├── CompactorTest.java       # 13 tests: L1, L2, L3, L4, reactive, preProcess
  ├── AgentLoopTest.java       # 8 tests (copied from s07)
  ├── ToolsTest.java           # 18 tests (copied from s07)
  ├── SubagentTest.java        # 5 tests (copied from s07)
  ├── SkillRegistryTest.java   # 10 tests (copied from s07)
  ├── TodoStateTest.java       # 10 tests (copied from s07)
  ├── HookRegistryTest.java    # 8 tests (copied from s07)
  ├── PermissionTest.java      # 13 tests (copied from s07)
  └── PathSafetyTest.java      # 4 tests (copied from s07)
docs/superpowers/plans/2026-06-16-s08-context-compact.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s08.*`) |
|---|---|
| `CONTEXT_LIMIT = 50000` | `CompactorConfig.contextLimit` |
| `KEEP_RECENT = 3` | `CompactorConfig.keepRecentToolResults` |
| `PERSIST_THRESHOLD = 30000` | `CompactorConfig.persistThreshold` |
| `tool_result_budget(messages, max_bytes=200_000)` | `Compactor.budgetToolResults(messages)` |
| `snip_compact(messages, max_messages=50)` | `Compactor.snipCompact(messages)` |
| `micro_compact(messages)` | `Compactor.microCompact(messages)` |
| `compact_history(messages)` | `Compactor.compactHistory(messages)` |
| `reactive_compact(messages)` | `Compactor.reactiveCompact(messages)` |
| `write_transcript(messages)` | `Compactor.writeTranscript` (private) |
| `summarize_history(messages)` | `Compactor.summarizeHistory` (private) |
| `if rounds_since_todo >= 3: inject reminder` | unchanged (s05) |
| `if block.name == "compact": compact_history()` | same — handled in `AgentLoop.executeRequests` |
| `try: response = ...; except prompt_too_long: reactive` | same — `try` around `model.chat`, `isPromptTooLong` checks the exception message |
| `messages[:] = tool_result_budget(messages)` | `messages` mutated in place (no slice assignment needed) |

The agent loop's structure is identical to s07 — only the four
preprocessor calls and the reactive fallback are new.

---

## Four layers — Spec

| Layer | Operation | Cost |
|---|---|---|
| L1 `snipCompact` | If `messages.size() > maxMessages`, keep head 3 + tail (max-3). Boundary guards: don't cut between `assistant(tool_use)` and the following `user(tool_result)`. | 0 API calls |
| L2 `microCompact` | Replace all but the most recent N `tool_result` blocks with a one-line placeholder. | 0 API calls |
| L3 `budgetToolResults` | If the last user message's text exceeds `toolResultBudget`, persist the full content to disk; replace with `<persisted-output>` marker + 2000-char preview. | 0 API calls |
| L4 `compactHistory` | If `estimateSize > contextLimit` (or the `compact` tool is called), write transcript, call LLM for summary, replace messages with `[Compacted]\n\n<summary>`. | 1 API call |
| Reactive `reactiveCompact` | Triggered when the streaming API throws `prompt_too_long`. Same as L4 + keeps the last 5 messages. | 1 API call |

**Execution order**: L3 → L1 → L2. Then L4 if size still over. Matches CC source.

---

## Run

```sh
cd /Users/clufeng/Code/cc
export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s08.Main)
```

## Try it

```
s08 >> read every .java file in src/main
   > read_file: Tools.java
   > read_file: PathSafety.java
   ...
   [after many tool calls]
   [old tool results get replaced with "[Earlier tool result compacted..." placeholders]
   ... model continues with the compacted context ...

s08 >> (when the context is too big)
   > compact
   [auto compact]
   [transcript saved: .../transcripts/transcript_xxx.jsonl]
   ... model starts a fresh turn with the LLM summary ...

s08 >> (with a huge history that exceeds the API's limit)
   ... error: prompt_too_long
   [reactive compact]
   ... last 5 messages + summary get sent to the model ...
```

---

## Notes on the design

- **Streaming vs non-streaming split** — the main loop uses `AnthropicStreamingChatModel` for token-by-token output (and dim thinking rendering), but the L4 summary is a single LLM call, so `Compactor` uses a separate non-streaming `AnthropicChatModel` instance. `StreamingChatModel` and `ChatModel` are separate interfaces in langchain4j 1.16.

- **No reflection** — `Compactor` is a plain class. `preProcess` mutates the input list in place; the four layer methods also mutate in place. `compactHistory` and `reactiveCompact` return new lists because they replace the history entirely.

- **Transcript persistence** — every L4 summary and reactive compact writes a JSONL transcript to `.transcripts/transcript_<timestamp>.jsonl` in the workdir. The teaching version doesn't provide a retrieval tool (the model just gets the summary), but the transcripts are there for post-hoc inspection.

- **Tool result persistence** — large tool results go to `.task_outputs/tool-results/<id>.txt`. The in-context replacement is a `<persisted-output>` marker with a Preview section (first 2000 chars) so the model can decide to read the full file if it needs to.

- **The `compact` tool is special-cased in `AgentLoop.executeRequests`** — not routed through the handler map, because it mutates the history list rather than returning a result. The result message `"[Compacted. Conversation history has been summarized.]"` is synthesised in-place.

- **Robust frontmatter parsing is s07's domain** — s08 inherits the Skill class and SkillRegistry unchanged. s08 only adds the four-layer pipeline and the `compact` tool.
