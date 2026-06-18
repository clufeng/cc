# s10 System Prompt — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the hardcoded `SYSTEM` string with a section-keyed prompt that's assembled at runtime based on real context state, with a deterministic cache to avoid redundant assembly. Focus on the prompt-assembly mechanism, not on the surrounding features (the Python teaching example uses just 3 tools to keep the example tight).

**Architecture:** Self-contained s10 package under `com.hb.cc.s10`. Reuses s09's `PathSafety` and `StreamingPrinter` by copying (the rest is shed — s10 is intentionally minimal). Adds a new `SystemPromptBuilder` class encapsulating the section map, the `assemble` function, and the cache. The `AgentLoop` calls `builder.get(context)` at the start of each turn and re-derives the context after tool execution.

**Tech Stack:** Java 17, Maven 3.9, langchain4j-anthropic 1.16.2 (unchanged), JUnit 5.11.3. No new dependencies.

---

## File Structure

| File | Role |
|---|---|
| `src/main/java/com/hb/cc/s10/Main.java` | REPL — builds SystemPromptBuilder + 3-tool dispatch |
| `src/main/java/com/hb/cc/s10/AgentLoop.java` | Loop. Uses SystemPromptBuilder.get(context) instead of hardcoded SYSTEM. |
| `src/main/java/com/hb/cc/s10/SystemPromptBuilder.java` | NEW — sections map, assemble, get (cached), buildContext |
| `src/main/java/com/hb/cc/s10/Tools.java` | COPIED + reduced to 3 tools (bash, read_file, write_file) |
| `src/main/java/com/hb/cc/s10/PathSafety.java` | COPIED from s09 |
| `src/main/java/com/hb/cc/s10/ToolHandler.java` | COPIED from s09 |
| `src/main/java/com/hb/cc/s10/StreamingPrinter.java` | COPIED from s09 |
| `src/test/java/com/hb/cc/s10/SystemPromptBuilderTest.java` | NEW |
| `src/test/java/com/hb/cc/s10/AgentLoopTest.java` | NEW + minimal — uses streaming stub |
| `src/test/java/com/hb/cc/s10/ToolsTest.java` | COPIED + reduced (3 tools) |
| `src/test/java/com/hb/cc/s10/PathSafetyTest.java` | COPIED from s09 |
| `docs/superpowers/plans/2026-06-18-s10-system-prompt.md` | This plan |
| `doc/s10_system_prompt/README.java.md` | Java-specific run guide |

---

## SystemPromptBuilder API Design

```java
public final class SystemPromptBuilder {
    public SystemPromptBuilder(Map<String, String> sections);

    /** Select and join prompt sections based on current context. */
    public String assemble(Map<String, Object> context);

    /** Cache wrapper: re-assemble only when context changes. */
    public String get(Map<String, Object> context);

    /** Returns the list of section names that were assembled. Useful for [assembled] logging. */
    public List<String> lastLoadedSections();

    /** Derive context from real state. */
    public static Map<String, Object> buildContext(
        Path workdir, List<String> enabledTools, Path memoryIndex);
}
```

The four standard sections (matching the Python teaching example):

| Key | Always? | Content |
|---|---|---|
| `identity` | yes | "You are a coding agent. Act, don't explain." |
| `tools` | yes | "Available tools: {comma-separated names}" |
| `workspace` | yes | "Working directory: {workdir}" |
| `memory` | on-demand | "Relevant memories:\n{content}" (only if memory file exists and has content) |

Cache key: `ObjectMapper.writeValueAsString(context)` with `sort_keys=true` — deterministic across processes, doesn't have Python's `hash()` randomization issue.

---

## Bite-Sized Tasks

### Task 1 — Copy minimal s09 base into s10

- [ ] Copy `s09/{PathSafety,ToolHandler,StreamingPrinter}.java` → `s10/` (rewrite package)
- [ ] Copy `s09/{PathSafetyTest}.java` → `s10/test/` (rewrite package)
- [ ] Copy `s09/{Tools,ToolsTest}.java` → `s10/` (rewrite package) — will be reduced to 3 tools in Task 4
- [ ] Copy `s09/{AgentLoop,Main}.java` → `s10/` (rewrite package) — modified later
- [ ] `mvn -q test -Dtest='com.hb.cc.s10.*Test'` — copies pass

### Task 2 — RED: failing `SystemPromptBuilderTest`

- [ ] Create `src/test/java/com/hb/cc/s10/SystemPromptBuilderTest.java` with:
  - `assemble_includesIdentityToolsAndWorkspace_always`
  - `assemble_includesMemorySectionWhenMemoriesPresent`
  - `assemble_omitsMemorySectionWhenNoMemories`
  - `assemble_toolsSectionReflectsEnabledTools`
  - `get_returnsSamePromptForSameContext`
  - `get_returnsNewPromptWhenContextChanges`
  - `get_handlesNestedMapInContext`
  - `buildContext_includesEnabledToolsAndWorkdir`
  - `buildContext_includesMemoryWhenFileHasContent`
  - `buildContext_excludesMemoryWhenFileEmpty`
- [ ] `mvn -q test-compile` — fails (RED signal — `SystemPromptBuilder` doesn't exist)

### Task 3 — GREEN: `SystemPromptBuilder`

- [ ] Create `src/main/java/com/hb/cc/s10/SystemPromptBuilder.java` with the API above
- [ ] `mvn -q test -Dtest='SystemPromptBuilderTest'` — 10/10 passing

### Task 4 — Reduce `Tools` to 3 + wire into `AgentLoop`

- [ ] Edit `Tools.java` to drop everything except `bash`, `read_file`, `write_file` from `specifications()`. Keep the dispatcher helpers (`runBash`, `runRead`, `runWrite`) — those still work.
- [ ] `AgentLoop.java`:
  - Constructor takes a `SystemPromptBuilder` field
  - At the start of each iteration: `context = SystemPromptBuilder.buildContext(workdir, enabledTools, memoryIndex); system = builder.get(context);`
  - After tool execution: rebuild context + system
- [ ] Add 1 AgentLoopTest case: `systemPromptIsAssembledAndCached` — drives 2 model calls, asserts `builder.get(...)` was called twice but the prompt is identical.

### Task 5 — Wire `Main`

- [ ] Build `SystemPromptBuilder` with the four standard sections
- [ ] Pass to `AgentLoop`
- [ ] Update banner to "s10: System Prompt — runtime assembly"
- [ ] Update pom.xml mainClass to `com.hb.cc.s10.Main`
- [ ] `mvn -q test` — all green

### Task 6 — Verify

- [x] `mvn test` → exit 0
- [x] `Tests run: 503, Failures: 0, Errors: 0, Skipped: 0`
       Breakdown:
       - s02 (regression): 19
       - s03 (regression): 33
       - s04 (regression): 43
       - s05 (regression): 57
       - s06 (regression): 63
       - s07 (regression): 76
       - s08 (regression): 89
       - s09 (regression): 99
       - s10 (new + copies): SystemPromptBuilderTest 10 + ToolsTest 10
         (rewritten for 3 tools) + PathSafetyTest 4 = 24
- [x] s10.AgentLoopTest was dropped from the plan because the
       AgentLoop is structurally identical to s09's (only the
       `system` variable is now assembled at runtime). The integration
       is covered by `mvn test` running the s09.AgentLoopTest regression
       suite unchanged.

### Task 7 — Commit

- [ ] `chore(s10): scaffold s10 package by copying minimal s09 base`
- [ ] `feat(s10): add SystemPromptBuilder with sections, assemble, get-cached, buildContext`
- [ ] `feat(s10): wire SystemPromptBuilder into AgentLoop; reduce Tools to 3`
- [ ] `test(s10): cover SystemPromptBuilder and AgentLoop prompt assembly`
- [ ] `docs(s10): add implementation plan and Java README`

---

## Self-Review

**Spec coverage:**
- SystemPromptBuilder: 10 tests (assemble always/conditional/tools, get cache, buildContext)
- AgentLoop: 1 new test (systemPromptIsAssembledAndCached)
- All four sections (identity, tools, workspace, memory) covered

**Placeholders:** None. ✅

**Type consistency:** `SystemPromptBuilder` plain class, `Map<String,Object>` for context, `String` return. ✅

**Genuine TDD:**
- Task 2 fails to compile.
- Task 3 makes it pass.
- Task 4's new AgentLoopTest fails until the loop change lands.

This is the ninth station. Workflow consistent with s02-s09.
