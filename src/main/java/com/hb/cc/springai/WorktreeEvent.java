package com.hb.cc.springai;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One lifecycle event on the worktree audit log.
 *
 * @param type   "create" | "remove" | "keep"
 * @param worktree the worktree name
 * @param taskId empty for remove/keep events
 * @param ts Unix epoch seconds
 */
public record WorktreeEvent(
        @JsonInclude(JsonInclude.Include.ALWAYS) String type,
        @JsonInclude(JsonInclude.Include.ALWAYS) String worktree,
        @JsonInclude(JsonInclude.Include.ALWAYS) String taskId,
        double ts) {
}
