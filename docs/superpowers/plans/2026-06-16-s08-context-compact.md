# s08 Context Compact — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a four-layer context-compaction pipeline that runs before every LLM call. Cheap structural operations first (0 API calls); only escalate to an LLM-driven summary (1 API call) when all cheap layers leave the context still too large. Plus a `compact` tool the model can call to trigger compaction on demand.

**Architecture:** Self-contained s08 package under `com.hb.cc.s08`. Reuses s07's hooks, sub-agent, and skill loading by copying. Adds a new `Compactor` class encapsulating all four layers + reactive. The `AgentLoop` calls `compactor.preProcess(history)` before each turn, then `compactor.compactIfNeeded(history)` if the size estimate is still over the threshold. A new `compact` tool calls `compactor.compactHistory(history)` and returns a confirmation. A new `reactiveCompact` is triggered when the API throws a "prompt too long" error.

**Tech Stack:** Java 17, Maven 3.9, langchain4j-anthropic 1.16.2 (unchanged), JUnit 5.11.3. No new dependencies.

---

## File Structure

| File | Role |
|---|---|
| `src/main/java/com/hb/cc/s08/Main.java` | REPL — builds Compactor + all sub-systems |
| `src/main/java/com/hb/cc/s08/AgentLoop.java` | Loop. Calls `compactor.preProcess` + `compactIfNeeded`; handles `compact` tool; reactive on API error |
| `src/main/java/com/hb/cc/s08/Compactor.java` | NEW — the four layers + reactive + transcript persistence |
| `src/main/java/com/hb/cc/s08/CompactorConfig.java` | NEW — record of constants (max messages, keep recent, thresholds, dirs) |
| `src/main/java/com/hb/cc/s08/Tools.java` | Adds `compact` ToolSpecification |
| `src/main/java/com/hb/cc/s08/Subagent.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/Skill.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/SkillRegistry.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/TodoState.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/Hooks.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/HookRegistry.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/Permission.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/PathSafety.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/ToolHandler.java` | COPIED from s07 |
| `src/main/java/com/hb/cc/s08/StreamingPrinter.java` | COPIED from s07 |
| `src/test/java/com/hb/cc/s08/CompactorTest.java` | NEW |
| `src/test/java/com/hb/cc/s08/AgentLoopTest.java` | Updated: at minimum, 1 case asserting preprocessor runs + 1 case asserting compact tool works |
| `src/test/java/com/hb/cc/s08/SubagentTest.java` | COPIED from s07 |
| `src/test/java/com/hb/cc/s08/SkillRegistryTest.java` | COPIED from s07 |
| `src/test/java/com/hb/cc/s08/TodoStateTest.java` | COPIED from s07 |
| `src/test/java/com/hb/cc/s08/ToolsTest.java` | Updated: 1 case for `compact` tool |
| `src/test/java/com/hb/cc/s08/HookRegistryTest.java` | COPIED from s07 |
| `src/test/java/com/hb/cc/s08/PermissionTest.java` | COPIED from s07 |
| `src/test/java/com/hb/cc/s08/PathSafetyTest.java` | COPIED from s07 |
| `docs/superpowers/plans/2026-06-16-s08-context-compact.md` | This plan |
| `doc/s08_context_compact/README.java.md` | Java-specific run guide |

---

## Compactor API Design

```java
public record CompactorConfig(
    int maxMessages,                // 50
    int keepRecentToolResults,      // 3
    int persistThreshold,           // 30_000 chars per result
    int toolResultBudget,           // 200_000 chars per last-user-message sum
    int contextLimit,               // 50_000 chars estimate
    int maxReactiveRetries,         // 1
    Path transcriptDir,             // .transcripts
    Path toolResultsDir             // .task_outputs/tool-results
) { public static CompactorConfig defaults(Path workdir) { ... } }

public final class Compactor {
    public Compactor(CompactorConfig config, ChatModel model);

    /** L3 → L1 → L2 — three preprocessors, 0 API calls. Mutates messages. */
    public void preProcess(List<ChatMessage> messages);

    /** L4 — if size still over threshold, replace with LLM summary. */
    public boolean compactIfNeeded(List<ChatMessage> messages);

    /** L4 directly — used by the `compact` tool. */
    public List<ChatMessage> compactHistory(List<ChatMessage> messages);

    /** Reactive — used when the API throws a "prompt too long" error. */
    public List<ChatMessage> reactiveCompact(List<ChatMessage> messages);

    /** Estimate: total character count of all messages. */
    public static int estimateSize(List<ChatMessage> messages);
}
```

The `ChatModel` is the non-streaming variant — used only for the L4 summary call. The streaming flow stays in the main loop.

---

## Four layers — Spec

| Layer | Operation | Cost |
|---|---|---|
| L3 `toolResultBudget` | For the last user message, sum the size of all `tool_result` blocks. If over budget, sort by size desc, persist the largest to disk, replace in-place with a `<persisted-output>` marker + 2000-char preview. | 0 API calls |
| L1 `snipCompact` | If message count > `maxMessages`, keep head 3 + tail (max-3). Boundary guards: don't separate `assistant(tool_use)` from `user(tool_result)`. | 0 API calls |
| L2 `microCompact` | Replace all but the most recent N `tool_result` blocks with a one-line placeholder. | 0 API calls |
| L4 `compactHistory` | If size still over `contextLimit`, write transcript, call LLM for summary, replace messages with `[{role:user, content:"[Compacted]\n\n"+summary}]`. | 1 API call |

Order: `budget → snip → micro` (matches CC source — budget persists the full content before micro replaces it with a placeholder).

---

## Bite-Sized Tasks

### Task 1 — Copy s07 base into s08

- [ ] Copy `s07/{Tools,PathSafety,ToolHandler,StreamingPrinter,Hooks,HookRegistry,Permission,TodoState,Subagent,Skill,SkillRegistry}.java` → `s08/` (rewrite package)
- [ ] Copy `s07/{ToolsTest,PathSafetyTest,PermissionTest,HookRegistryTest,TodoStateTest,SubagentTest,SkillRegistryTest}.java` → `s08/test/` (rewrite package)
- [ ] Copy `s07/{AgentLoop,Main}.java` → `s08/` (rewrite package) — modified later
- [ ] Copy `s07/AgentLoopTest.java` → `s08/test/` (rewrite package) — modified later
- [ ] `mvn -q test -Dtest='com.hb.cc.s08.*Test'` — copies pass

### Task 2 — RED: failing `CompactorTest`

- [ ] Create `src/test/java/com/hb/cc/s08/CompactorTest.java` with:
  - `estimateSize_returnsTotalCharCount`
  - `snip_noOpIfUnderThreshold`
  - `snip_trimsMiddleWhenOverThreshold`
  - `snip_doesNotSeparateToolUseFromToolResult`
  - `micro_noOpIfFewToolResults`
  - `micro_replacesOldResultsWithPlaceholder`
  - `micro_keepsRecentNResultsIntact`
  - `budget_noOpIfUnderThreshold`
  - `budget_persistsLargeResultsToDisk`
  - `budget_replacesWithPersistedMarkerAndPreview`
  - `compactHistory_writesTranscriptAndReplacesWithSummary`
  - `reactiveCompact_keepsLast5Messages`
  - `preProcess_runsBudgetThenSnipThenMicro`
- [ ] `mvn -q test-compile` — fails (RED signal — `Compactor` doesn't exist)

### Task 3 — GREEN: `CompactorConfig` + `Compactor`

- [ ] Create `src/main/java/com/hb/cc/s08/CompactorConfig.java`
- [ ] Create `src/main/java/com/hb/cc/s08/Compactor.java` with the four layers + reactive
- [ ] `mvn -q test -Dtest='CompactorTest'` — 13/13 passing

### Task 4 — Wire `compact` into `Tools` + `AgentLoop`

- [ ] Add `compact` ToolSpecification in `Tools.specifications()` (the 9th tool)
- [ ] Add `runCompact(Compactor, List)` to `Tools.java` — calls `compactor.compactHistory(history)`
- [ ] Modify `AgentLoop.run`:
  - At the start of each turn: `compactor.preProcess(history); if (compactor.compactIfNeeded(history)) { /* size over threshold → summary already replaced */ }`
  - Catch `RuntimeException` with "prompt too long" / "too many tokens" message and call `compactor.reactiveCompact(history)`
  - When the `compact` tool is called: call `runCompact` and return its result; this triggers a fresh turn
- [ ] `mvn -q test -Dtest='AgentLoopTest'` — must pass

### Task 5 — RED → GREEN: `AgentLoopTest` integration

- [ ] Add tests:
  - `preProcessRunsBeforeLlmCall` — script 10+ read_file tool_uses, assert the last user message has old tool_results replaced with placeholders
  - `compactToolSummarizesHistory` — script `compact` tool_use, assert the model call after returns a fresh user message with `[Compacted]` content
- [ ] `mvn -q test -Dtest='AgentLoopTest'` — must pass

### Task 6 — Wire `Main`

- [ ] Build `Compactor` with `CompactorConfig.defaults(workdir)`
- [ ] Update banner to "s08: Context Compact — four-layer compaction pipeline"
- [ ] Update pom.xml mainClass to `com.hb.cc.s08.Main`
- [ ] `mvn -q test` — all green

### Task 7 — Verify

- [x] `mvn test` → exit 0
- [x] `Tests run: 380, Failures: 0, Errors: 0, Skipped: 0`
       Breakdown:
       - s02 (regression): 19
       - s03 (regression): 33
       - s04 (regression): 43
       - s05 (regression): 57
       - s06 (regression): 63
       - s07 (regression): 76
       - s08 (new + copies): CompactorTest 13 + AgentLoopTest 8 + ToolsTest 18
         + SubagentTest 5 + SkillRegistryTest 10 + TodoStateTest 10
         + HookRegistryTest 8 + PermissionTest 13 + PathSafetyTest 4 = 89
- [x] Compactor 13 tests cover L1 (snip), L2 (micro), L3 (budget), L4
       (compact_history), reactive, and the preProcess entry point.

### Task 8 — Commit

- [ ] `chore(s08): scaffold s08 package by copying s07 base`
- [ ] `feat(s08): add Compactor with four-layer compaction pipeline + reactive`
- [ ] `feat(s08): add compact tool + wire preProcess/compactIfNeeded/reactiveCompact into AgentLoop`
- [ ] `test(s08): cover Compactor layers, compact tool, and AgentLoop preprocessor integration`
- [ ] `docs(s08): add implementation plan and Java README`

---

## Self-Review

**Spec coverage:**
- Compactor: 13 tests (3 per layer + compact_history + reactive + preProcess)
- runCompact: 1 ToolsTest case
- AgentLoop integration: 2 AgentLoopTest cases (preProcess + compact tool)
- Four layers + reactive + compact tool all covered

**Placeholders:** None. ✅

**Type consistency:** `CompactorConfig` record, `Compactor.preProcess(void)`, `Compactor.compactIfNeeded(boolean)` (true if compacted), `Compactor.compactHistory(List<ChatMessage>)`, `Compactor.reactiveCompact(List<ChatMessage>)`. ✅

**Genuine TDD:**
- Task 2 fails to compile.
- Task 3 makes it pass.
- Task 5 fails (no compaction in AgentLoop yet) — fixed by Task 4 in the same commit.

This is the seventh station. Workflow consistent with s02-s07.
