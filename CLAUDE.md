# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Java/Maven teaching stations (s01–s20) that implement Claude Code internals in isolation, plus a Spring AI 1.1.8 port of s20 under `com.hb.cc.springai`. Each station is a minimal, runnable harness demonstrating one mechanism.

## Build & Test

```sh
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@17/17.0.14/libexec/openjdk.jdk/Contents/Home
mvn -q test                    # All tests
mvn -q exec:java               # Run s20 (default)
mvn -q exec:java -Dexec.mainClass=com.hb.cc.s06.Main  # Run specific station
```

Test count: 2618 tests (2579 s01–s20 + 39 springai).

## Architecture

### Two Parallel Implementations

- **s01–s20 packages** (`com.hb.cc.s01` … `com.hb.cc.s20`): Use langchain4j-anthropic 1.16.2. Each station is self-contained.
- **springai package** (`com.hb.cc.springai`): Spring AI 1.1.8 port of s20. Same tool dispatch model (`Map<String, ToolHandler>`), same loop logic — only the adapter layer differs.

### s20 Layered Compaction (each model turn)

1. `tool_result_budget` — persist large outputs to disk
2. `snip_compact` — drop middle range if too long
3. `micro_compact` — replace long-ago tool results
4. `estimateSize > 50_000` — model-call summary replaces history

### s20 Recovery

- 3-attempt retry on HTTP 429/529
- 2 consecutive 529s → swap to `FALLBACK_MODEL_ID`
- `isPromptTooLongError` triggers reactive compaction

### Station Numbering

Stations s01–s07 predate s08 and later; not all stations have a complete set of source files. The source set grows as stations add features.

## Key Files

| File | Purpose |
|------|---------|
| `AgentLoop.java` | Core read → model → dispatch → loop (s20 has 5 files, not one) |
| `Tools.java` | Tool handler registry (static `Map<String, ToolCallback>`) |
| `Compactor.java` | Layered context size control |
| `WorktreeRegistry.java` | Git worktree management under `.worktrees/` |
| `CronScheduler.java` | Persistent cron jobs in `.scheduled_tasks.json` |
| `MessageBus.java` | Inter-agent message routing for team features |
| `MCPClient.java` | MCP server stdio connector |

## Environment Variables

```sh
ANTHROPIC_API_KEY=sk-ant-...   # Required
MODEL_ID=claude-sonnet-4-6     # Defaults to haiku
FALLBACK_MODEL_ID              # Used after 2 consecutive 529 errors
JAVA_HOME                      # Must point to JDK 17
```
