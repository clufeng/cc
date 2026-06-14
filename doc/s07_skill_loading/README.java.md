# s07: Skill Loading — Java (langchain4j) reference

A 1:1 port of `code.py` to Java 17 / Maven / langchain4j `1.16.2`. s07 adds
an 8th tool `load_skill` plus a two-level knowledge loading scheme:
catalog in SYSTEM at startup, full content on demand.

Package: `com.hb.cc.s07`

---

## Layout

```
pom.xml                                            # mainClass = com.hb.cc.s07.Main
src/main/java/com/hb/cc/s07/
  ├── Main.java            # REPL — builds SkillRegistry, injects catalog
  ├── AgentLoop.java       # Loop. Unchanged — `load_skill` is just a tool
  ├── Subagent.java        # (copied from s06)
  ├── Skill.java           # NEW — record (name, description, content)
  ├── SkillRegistry.java   # NEW — scan + parse + catalog + lookup
  ├── Tools.java           # 8 tools (7 from s06 + new load_skill)
  ├── TodoState.java       # (copied from s06)
  ├── Hooks.java           # (copied from s06)
  ├── HookRegistry.java    # (copied from s06)
  ├── Permission.java      # (copied from s06)
  ├── PathSafety.java      # (copied from s06)
  ├── ToolHandler.java     # (copied from s06)
  └── StreamingPrinter.java
src/test/java/com/hb/cc/s07/
  ├── SkillRegistryTest.java   # 10 tests: scan, parse, catalog, lookup
  ├── AgentLoopTest.java      # 8 tests (7 from s06 + 1 new catalog injection)
  ├── ToolsTest.java          # 18 tests (16 from s06 + 2 new runLoadSkill)
  ├── SubagentTest.java       # 5 tests (copied from s06)
  ├── TodoStateTest.java      # 10 tests (copied from s06)
  ├── HookRegistryTest.java   # 8 tests (copied from s06)
  ├── PermissionTest.java     # 13 tests (copied from s06)
  └── PathSafetyTest.java     # 4 tests (copied from s06)
docs/superpowers/plans/2026-06-14-s07-skill-loading.md
```

## Mapping to the Python source

| Python (`code.py`) | Java (`com.hb.cc.s07.*`) |
|---|---|
| `SKILLS_DIR` (config) | `Main` constructs `SkillRegistry(Path.of("skills"))` (relative to workdir) |
| `SKILL_REGISTRY: dict[str, dict]` | `SkillRegistry` (private `Map<String, Skill>`) |
| `_scan_skills()` | `SkillRegistry` constructor (eager scan) |
| `_parse_frontmatter(text)` | `SkillRegistry.parseFrontmatter(String)` |
| `list_skills() -> "name + desc catalog"` | `SkillRegistry.catalog()` |
| `load_skill(name) -> content` | `Tools.runLoadSkill(SkillRegistry, String)` |
| `TOOLS.append({"name": "load_skill", ...})` | `Tools.specifications()` includes `load_skill` |
| `TOOL_HANDLERS["load_skill"] = load_skill` | `Tools.handlers(workdir, todoState, subagent, skillRegistry)` |
| `build_system() = base + catalog + load_skill note` | `Main` builds the SYSTEM message with the same template |

The agent loop itself is **completely unchanged**. `load_skill` is just
another tool in the dispatch map.

---

## Two-level design

| Level | Where | What | Cost |
|---|---|---|---|
| 1. Catalog | SYSTEM prompt at startup | name + one-line description per skill | ~100 tokens/skill |
| 2. Content | `load_skill` tool_result | full `SKILL.md` (frontmatter + body) | ~2000 tokens/skill, on demand |

The model always knows which skills exist (cheap) and only pays the
full content cost when it asks for one.

---

## Run

```sh
cd /Users/clufeng/Code/cc
# Optionally create a skills/ dir with one or more SKILL.md files:
mkdir -p skills
cat > skills/code-review/SKILL.md <<'YAML'
---
name: code-review
description: Use this when reviewing code for style, correctness, or test coverage.
---
When reviewing code:
  1. Read the file end-to-end
  2. Identify the most important issues
  3. Suggest concrete fixes
YAML

export ANTHROPIC_API_KEY=sk-ant-...
export MODEL_ID=claude-sonnet-4-6
# optional: export ANTHROPIC_BASE_URL=https://your-gateway.example.com

mvn -q compile
mvn -q exec:java
# (defaults to com.hb.cc.s07.Main)
```

## Try it

```
s07 >> What skills are available?
   Skills available:
   - **code-review**: Use this when reviewing code for style, correctness, or test coverage.
   (model already saw the catalog in SYSTEM)

s07 >> Load the code-review skill and review src/main/java/com/hb/cc/s07/Main.java
   > load_skill
   ## Loaded: code-review
   When reviewing code:
     1. Read the file end-to-end
     ...
   (the model now uses these instructions in its next reply)

s07 >> (use a subagent for the review)
   > task
   [Subagent spawned]
     [sub] load_skill: code-review
     [sub] read_file: Main.java
   [Subagent done]
   ... (parent sees only the sub-agent's summary, NOT the loaded skill content or the file read)
```

---

## Notes on the design

- **No new dependencies** — the Python version uses `pyyaml`; the Java port writes a 30-line minimal frontmatter parser inline. The parser is exposed as a package-private static method on `SkillRegistry` so it can be tested directly.
- **Lookups go through the registry** — `load_skill` takes a name and looks it up in the in-memory `Map<String, Skill>`. The model never gives a path; there's no path-traversal surface.
- **Sub-agent doesn't get skills** — the sub-agent's `SUB_SYSTEM` is the plain "complete the task" prompt, not the catalog-injected SYSTEM. The teaching version's simplification: the sub-agent is a focused worker, not a knowledge loader.
- **Catalog is rebuilt per `Main.main` invocation** — startup cost is O(N skills) where N is small. No caching layer; restart picks up edits to `SKILL.md`.
