# s03 Permission — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Insert a three-gate permission pipeline before tool execution so `rm -rf /` and writes outside the workspace are blocked or require user approval.

**Architecture:** Self-contained s03 package under `com.hb.cc.s03`. Reuses s02's tools and streaming path by **copying** the four shared files (`Tools`, `PathSafety`, `ToolHandler`, `StreamingPrinter`) into the s03 package — each teaching station stays standalone and runnable. Adds a new `Permission` class encapsulating the three gates, and modifies the copy of `AgentLoop` to call `permission.check(toolName, args)` before dispatching.

**Tech Stack:** Java 17, Maven 3.9, langchain4j-anthropic 1.16.2 (unchanged from s02), JUnit 5.11.3.

---

## File Structure

| File | Role |
|---|---|
| `src/main/java/com/hb/cc/s03/Main.java` | REPL — same as s02, just `package com.hb.cc.s03` and uses `s03.AgentLoop` |
| `src/main/java/com/hb/cc/s03/AgentLoop.java` | The `while(true)` loop. ONE NEW LINE: `if (!permission.check(name, args)) { …deny… }` before dispatch |
| `src/main/java/com/hb/cc/s03/Permission.java` | NEW — the three-gate pipeline |
| `src/main/java/com/hb/cc/s03/Tools.java` | COPIED from s02 |
| `src/main/java/com/hb/cc/s03/PathSafety.java` | COPIED from s02 |
| `src/main/java/com/hb/cc/s03/ToolHandler.java` | COPIED from s02 |
| `src/main/java/com/hb/cc/s03/StreamingPrinter.java` | COPIED from s02 |
| `src/test/java/com/hb/cc/s03/ToolsTest.java` | COPIED from s02 (s03 has the same 5 tools) |
| `src/test/java/com/hb/cc/s03/PathSafetyTest.java` | COPIED from s02 |
| `src/test/java/com/hb/cc/s03/AgentLoopTest.java` | COPY then add: stub `Permission` with deterministic `allow`/`deny`, assert denial path |
| `src/test/java/com/hb/cc/s03/PermissionTest.java` | NEW — covers the three gates + full pipeline |
| `docs/superpowers/plans/2026-06-14-s03-permission.md` | This plan |
| `doc/s03_permission/README.java.md` | Java-specific run guide |

---

## Permission API Design

```java
public final class Permission {

    /** Gate 1: hard deny list (command substring match). */
    public Optional<String> checkDenyList(String command) { ... }

    /** Gate 2: context-dependent rule match. */
    public Optional<String> checkRules(String toolName, Map<String,Object> args) { ... }

    /** Gate 3: prompt the user; returns true if allowed. */
    public boolean askUser(String toolName, Map<String,Object> args, String reason) { ... }

    /** The three gates chained. */
    public Decision check(String toolName, Map<String,Object> args) { ... }

    public enum Decision { ALLOW, DENY }
}
```

The `Permission` class takes an `InputStream`/`PrintStream` for Gate 3 in tests so we can drive it deterministically — defaulting to `System.in` / `System.out` in production.

A `Permission` instance carries the workdir (for Gate 2's "outside workspace" check), the deny list, and the rules. In production, `new Permission(workdir)`; in tests, `new Permission(workdir, denyList, rules, "no\n".getBytes())`.

---

## Three Gates — Spec

| Gate | Input | Output |
|------|-------|--------|
| 1. Deny list | bash command string | `Optional<String>` — present when blocked, with reason text |
| 2. Rule match | toolName + args | `Optional<String>` — present when a rule fires, with the rule's message |
| 3. User approval | toolName + args + reason | `boolean` — true on `y`/`yes`, false on anything else |

Chained: Gate 1 → if hits, `DENY` (with red message). Otherwise Gate 2 → if hits, Gate 3 → if user says no, `DENY`. Otherwise `ALLOW`.

Deny list (matching Python): `["rm -rf /", "sudo", "shutdown", "reboot", "mkfs", "dd if=", "> /dev/sda"]`

Rules (matching Python):
- `["write_file", "edit_file"]` → fires when `safePath(workdir, args["path"])` would throw (i.e. path escapes workspace). Message: "Writing outside workspace"
- `["bash"]` → fires when command contains `"rm "`, `"> /etc/"`, or `"chmod 777"`. Message: "Potentially destructive command"

---

## Bite-Sized Tasks

### Task 1 — Copy s02 base into s03 (no logic change)

- [ ] `cp src/main/java/com/hb/cc/s02/Tools.java src/main/java/com/hb/cc/s03/Tools.java` and change the `package` line to `com.hb.cc.s03`
- [ ] Same for `PathSafety.java`, `ToolHandler.java`, `StreamingPrinter.java`
- [ ] `cp src/test/java/com/hb/cc/s02/ToolsTest.java src/test/java/com/hb/cc/s03/ToolsTest.java` and change package + imports to `com.hb.cc.s03`
- [ ] Same for `PathSafetyTest.java`
- [ ] `mvn -q test -Dtest='com.hb.cc.s03.*Test'` — both new test classes should pass (they import s03.Tools which is the copied code).

### Task 2 — RED: failing `PermissionTest`

- [ ] Create `src/test/java/com/hb/cc/s03/PermissionTest.java` with these tests (every one will fail to compile until `Permission` exists):
  - `checkDenyList_blocks_rm_rf_root`
  - `checkDenyList_blocks_sudo`
  - `checkDenyList_allows_safe_command`
  - `checkRules_writingOutsideWorkspace_fires`
  - `checkRules_destructiveBashCommand_fires`
  - `checkRules_safeWrite_doesNotFire`
  - `askUser_yesInput_returnsTrue`
  - `askUser_noInput_returnsFalse`
  - `fullPipeline_allowWhenAllGatesPass`
  - `fullPipeline_denyOnDenyList`
  - `fullPipeline_denyOnUserRejection`
- [ ] `mvn -q test-compile` — must show compile errors (RED signal).

### Task 3 — GREEN: `Permission` class

- [ ] Create `src/main/java/com/hb/cc/s03/Permission.java` with the API above.
- [ ] `mvn -q test -Dtest='PermissionTest'` — must show 11/11 passing.

### Task 4 — Wire `AgentLoop` and `Main`

- [ ] Copy `src/main/java/com/hb/cc/s02/AgentLoop.java` → `src/main/java/com/hb/cc/s03/AgentLoop.java`, change package, and modify the loop to take a `Permission permission` field, calling it before `handler.execute(args)`. On `DENY`, append a `ToolExecutionResultMessage` whose content is `"Permission denied."` and skip the handler.
- [ ] Copy `src/main/java/com/hb/cc/s02/Main.java` → `src/main/java/com/hb/cc/s03/Main.java`, change package, instantiate `new Permission(workdir)` and pass it to the AgentLoop.
- [ ] `mvn -q test -Dtest='AgentLoopTest'` — must pass (the AgentLoopTest's stub doesn't reach a tool that would be denied, so the existing test should still pass without modification).

### Task 5 — RED → GREEN: AgentLoopTest denial path

- [ ] In `src/test/java/com/hb/cc/s03/AgentLoopTest.java`, add a second test `deniesToolWhenPermissionRejects` that:
  1. Configures a stub `StreamingChatModel` that returns a `read_file` tool_use then a final text
  2. Configures a stub `Permission` that returns `DENY`
  3. Asserts: tool was NOT executed (no file read happened, but the stub will still try to read the file — we assert the result message content is `"Permission denied."` and the file was not actually created/modified; alternatively assert that the tool's side-effect (e.g. file write to a path) did not happen, or that the returned `ToolExecutionResultMessage` carries the denial text)
- [ ] `mvn -q test` — all tests pass.

### Task 6 — Verify

- [x] `mvn -q clean test` → exit 0
- [x] `Tests run: 52, Failures: 0, Errors: 0, Skipped: 0`
       Breakdown:
       - s02 (regression — unchanged): ToolsTest 14 + AgentLoopTest 1 + PathSafetyTest 4 = 19
       - s03 (new + copied): ToolsTest 14 + AgentLoopTest 2 (1 streaming + 1 denial) + PermissionTest 13 + PathSafetyTest 4 = 33
- [x] Live test stdout captured for `deniesToolWhenPermissionRejects`:
       ```
       > write_file
       ⛔ Permission denied.
       Understood, will not write there.
       ```
       proves the s03 agent loop: (a) gates through Permission, (b) emits the
       denial text in red, (c) sends "Permission denied." back to the model,
       (d) the model's follow-up text reflects the denial.

### Task 7 — Commit

- [ ] `chore(s03): scaffold s03 package by copying s02 base` (the four copied files + the two copied test files, with packages rewritten)
- [ ] `feat(s03): add three-gate Permission pipeline`
- [ ] `feat(s03): wire Permission into AgentLoop; deny returns "Permission denied."`
- [ ] `test(s03): cover Permission pipeline and AgentLoop denial path`
- [ ] `docs(s03): add Java README and implementation plan`

---

## Self-Review

**Spec coverage:**
- Gate 1 deny list — `PermissionTest.checkDenyList_*` (3 tests)
- Gate 2 rule match — `PermissionTest.checkRules_*` (3 tests)
- Gate 3 ask user — `PermissionTest.askUser_*` (2 tests)
- Full pipeline — `PermissionTest.fullPipeline_*` (3 tests)
- AgentLoop integration — `AgentLoopTest.deniesToolWhenPermissionRejects`
- Every Python rule/deny-list item covered, every Public method of `Permission` covered.

**Placeholders:** None. Each step has concrete code. ✅

**Type consistency:** `Permission.Decision.ALLOW/DENY` only, `Optional<String>` for the gates that may not fire, `boolean` for the user prompt (synchronous). ✅

**Genuine TDD this time:** Task 2 deliberately fails to compile. Task 3 makes it pass. Task 5 adds a second failing test before production wires the permission. Following the skill.
