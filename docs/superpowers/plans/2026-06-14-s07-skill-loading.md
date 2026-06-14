# s07 Skill Loading — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an 8th tool `load_skill` that returns the full content of a SKILL.md file. At startup, the harness scans a `skills/` directory and injects a one-line-per-skill catalog into the SYSTEM prompt — the model always knows what's available without paying the token cost of full content. Full content is only loaded on demand.

**Architecture:** Self-contained s07 package under `com.hb.cc.s07`. Reuses s06's hooks, sub-agent, and todo system by copying. Adds a new `Skill` record and a new `SkillRegistry` class that:
1. Scans a directory at construction time
2. Parses each `SKILL.md`'s YAML frontmatter (`name`, `description`)
3. Provides `catalog()` for the SYSTEM prompt and `load(name)` for the runtime tool

A new `load_skill` tool calls `SkillRegistry.load(name)` and returns the full content (or "Skill not found: X" on miss).

**Tech Stack:** Java 17, Maven 3.9, langchain4j-anthropic 1.16.2 (unchanged), JUnit 5.11.3. No new dependencies — frontmatter parsing is a small line-based parser (no jackson-yaml).

---

## File Structure

| File | Role |
|---|---|
| `src/main/java/com/hb/cc/s07/Main.java` | REPL — builds `SkillRegistry`, injects catalog into SYSTEM |
| `src/main/java/com/hb/cc/s07/AgentLoop.java` | Loop. Unchanged — `load_skill` is just another dispatched tool |
| `src/main/java/com/hb/cc/s07/Subagent.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/Skill.java` | NEW — record `(String name, String description, String content)` |
| `src/main/java/com/hb/cc/s07/SkillRegistry.java` | NEW — scan dir + parse + lookup + catalog |
| `src/main/java/com/hb/cc/s07/Tools.java` | Adds `load_skill` ToolSpecification + `runLoadSkill` |
| `src/main/java/com/hb/cc/s07/TodoState.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/Hooks.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/HookRegistry.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/Permission.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/PathSafety.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/ToolHandler.java` | COPIED from s06 |
| `src/main/java/com/hb/cc/s07/StreamingPrinter.java` | COPIED from s06 |
| `src/test/java/com/hb/cc/s07/SkillRegistryTest.java` | NEW |
| `src/test/java/com/hb/cc/s07/AgentLoopTest.java` | Updated: assert SYSTEM prompt contains the catalog |
| `src/test/java/com/hb/cc/s07/SubagentTest.java` | COPIED from s06 |
| `src/test/java/com/hb/cc/s07/TodoStateTest.java` | COPIED from s06 |
| `src/test/java/com/hb/cc/s07/ToolsTest.java` | Updated: 1 case for `runLoadSkill` |
| `src/test/java/com/hb/cc/s07/HookRegistryTest.java` | COPIED from s06 |
| `src/test/java/com/hb/cc/s07/PermissionTest.java` | COPIED from s06 |
| `src/test/java/com/hb/cc/s07/PathSafetyTest.java` | COPIED from s06 |
| `docs/superpowers/plans/2026-06-14-s07-skill-loading.md` | This plan |
| `doc/s07_skill_loading/README.java.md` | Java-specific run guide |

---

## API Design

```java
public record Skill(String name, String description, String content) {}

public final class SkillRegistry {
    /** Build a registry by scanning a directory for SKILL.md files. */
    public SkillRegistry(Path skillsDir);

    /** Render a one-line-per-skill catalog for injection into SYSTEM. */
    public String catalog();

    /** Look up a skill by name; returns null if not present. */
    public Skill get(String name);

    /** All loaded skills (read-only). */
    public List<Skill> all();

    /** Number of skills loaded. */
    public int size();
}
```

The frontmatter parser handles the simple `key: value` shape used by SKILL.md:

```
---
name: code-review
description: Use this when reviewing code
---
body content follows
```

It splits on the leading `---` (and a second `---`) and parses `key: value` lines
linearly. If `name` is missing from frontmatter, the directory name is used.
If `description` is missing, the first heading line is used as a fallback.

The `load_skill` tool:
- Input: `{ "name": "<skill-name>" }`
- Output: full `SKILL.md` content, or `"Skill not found: <name>"`
- Lookup via `SkillRegistry.get(name)` — no path traversal, since the user
  gives a name and we look it up in the registry

---

## Bite-Sized Tasks

### Task 1 — Copy s06 base into s07

- [ ] Copy `s06/{Tools,PathSafety,ToolHandler,StreamingPrinter,Hooks,HookRegistry,Permission,TodoState,Subagent}.java` → `s07/` (rewrite package)
- [ ] Copy `s06/{ToolsTest,PathSafetyTest,PermissionTest,HookRegistryTest,TodoStateTest,SubagentTest}.java` → `s07/test/` (rewrite package)
- [ ] Copy `s06/{AgentLoop,Main}.java` → `s07/` (rewrite package) — modified later
- [ ] Copy `s06/AgentLoopTest.java` → `s07/test/` (rewrite package) — modified later
- [ ] `mvn -q test -Dtest='com.hb.cc.s07.*Test'` — copies pass

### Task 2 — RED: failing `SkillRegistryTest`

- [ ] Create `src/test/java/com/hb/cc/s07/SkillRegistryTest.java` with:
  - `scan_loadsAllSkillsInDirectory`
  - `scan_parsesNameAndDescriptionFromFrontmatter`
  - `scan_fallsBackToDirectoryNameWhenFrontmatterHasNoName`
  - `scan_ignoresDirectoriesWithoutSkillMd`
  - `catalog_rendersOneLinePerSkill`
  - `catalog_emptyRegistryReturnsSentinel`
  - `get_returnsSkillByName`
  - `get_missingSkillReturnsNull`
  - `size_emptyDirIsZero`
  - `malformedFrontmatter_doesNotCrash`
- [ ] `mvn -q test-compile` — fails (RED signal — `Skill`/`SkillRegistry` don't exist).

### Task 3 — GREEN: implement `Skill` + `SkillRegistry`

- [ ] Create `src/main/java/com/hb/cc/s07/Skill.java` (record)
- [ ] Create `src/main/java/com/hb/cc/s07/SkillRegistry.java` with the API above
- [ ] `mvn -q test -Dtest='SkillRegistryTest'` — 10/10 passing

### Task 4 — Wire `load_skill` into `Tools`

- [ ] Add to `Tools.java`:
  - `public static String runLoadSkill(SkillRegistry registry, String name)`
  - Add `load_skill` entry to `specifications()` (the 8th tool)
  - Add overload `Tools.handlers(workdir, todoState, subagent, registry)` that
    routes `load_skill` → `runLoadSkill`
- [ ] `mvn -q test -Dtest='ToolsTest'` — 16 existing tests still pass
- [ ] Add 1 new ToolsTest case: `runLoadSkill_returnsContent`

### Task 5 — Wire `Main` to build the registry + inject catalog

- [ ] In `Main.java`:
  - Construct `SkillRegistry` from `Path.of("skills")` (relative to workdir)
  - If the dir doesn't exist, log a warning and proceed with empty registry
  - Build the system prompt with `SkillRegistry.catalog()` injected
  - Pass the registry through to `Tools.handlers(...)` so `load_skill` dispatches
- [ ] Update banner to "s07: Skill Loading — catalog in SYSTEM, content on demand"
- [ ] Update pom.xml mainClass to `com.hb.cc.s07.Main`
- [ ] `mvn -q test` — all green

### Task 6 — RED → GREEN: AgentLoopTest catalog check

- [ ] Add a test `systemPromptIncludesSkillCatalog` that:
  1. Creates a temp `skills/` dir with one SKILL.md
  2. Builds the registry + system message
  3. Asserts the system message text contains `- **test-skill**: a test skill`
- [ ] `mvn -q test -Dtest='AgentLoopTest'` — must pass

### Task 7 — Verify

- [x] `mvn clean test` → exit 0
- [x] `Tests run: 291, Failures: 0, Errors: 0, Skipped: 0`
       Breakdown:
       - s02 (regression): 19
       - s03 (regression): 33
       - s04 (regression): 43
       - s05 (regression): 57
       - s06 (regression): 63
       - s07 (new + copies): SkillRegistryTest 10 + AgentLoopTest 8 (1 new)
         + ToolsTest 18 (2 new) + SubagentTest 5 + TodoStateTest 10
         + HookRegistryTest 8 + PermissionTest 13 + PathSafetyTest 4 = 76
- [x] `systemPromptIncludesSkillCatalog` integration test confirms the
       catalog line `- **test-skill**: a test skill` makes it into the
       SYSTEM message the model actually sees.

### Task 8 — Commit

- [ ] `chore(s07): scaffold s07 package by copying s06 base`
- [ ] `feat(s07): add Skill + SkillRegistry with frontmatter parser and catalog`
- [ ] `feat(s07): add load_skill tool + SYSTEM prompt catalog injection`
- [ ] `test(s07): cover SkillRegistry, runLoadSkill, and AgentLoop system-prompt injection`
- [ ] `docs(s07): add implementation plan and Java README`

---

## Self-Review

**Spec coverage:**
- SkillRegistry: 10 tests (scan, parse, catalog, get, size, edge cases)
- runLoadSkill: 1 ToolsTest case
- SYSTEM prompt: 1 AgentLoopTest case
- Two-level design (catalog in SYSTEM, content on demand via tool) covered

**Placeholders:** None. ✅

**Type consistency:** `Skill` record, `SkillRegistry.catalog() -> String`, `SkillRegistry.get(String) -> Skill`. ✅

**Genuine TDD:**
- Task 2 fails to compile.
- Task 3 makes it pass.
- Task 6 fails (no system-prompt injection yet) — fixed by Task 5 in the same commit.

This is the sixth station. Workflow consistent with s02-s06.
