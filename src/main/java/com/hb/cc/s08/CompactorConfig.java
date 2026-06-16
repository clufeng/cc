package com.hb.cc.s08;

import java.nio.file.Path;

/**
 * Configuration constants for {@link Compactor}.
 *
 * <p>Mirrors the Python teaching example's module-level constants
 * (CONTEXT_LIMIT, KEEP_RECENT, PERSIST_THRESHOLD) plus the directory
 * layout (transcript + tool-results) and the reactive retry limit.
 *
 * @param maxMessages               max history length before snip kicks in (50)
 * @param keepRecentToolResults     micro_compact keeps the most recent N
 *                                   tool_results intact (3)
 * @param persistThreshold          per-result char length above which
 *                                   tool_result_budget persists to disk (30_000)
 * @param toolResultBudget          sum of all tool_result blocks in the
 *                                   last user message; if exceeded, the
 *                                   largest blocks are persisted (200_000)
 * @param contextLimit              character-count estimate at which the
 *                                   LLM summary (L4) is triggered (50_000)
 * @param maxReactiveRetries        retry budget for the reactive_compact
 *                                   emergency path (1)
 * @param transcriptDir             where compact_history writes the
 *                                   full-conversation JSONL
 * @param toolResultsDir            where tool_result_budget persists
 *                                   large outputs
 */
public record CompactorConfig(
        int maxMessages,
        int keepRecentToolResults,
        int persistThreshold,
        int toolResultBudget,
        int contextLimit,
        int maxReactiveRetries,
        Path transcriptDir,
        Path toolResultsDir
) {

    /** Default values matching the Python teaching example, with dirs under workdir. */
    public static CompactorConfig defaults(Path workdir) {
        return new CompactorConfig(
                50,
                3,
                30_000,
                200_000,
                50_000,
                1,
                workdir.resolve(".transcripts"),
                workdir.resolve(".task_outputs").resolve("tool-results"));
    }
}
