package com.hb.cc.s18;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One lifecycle event on the worktree audit log.
 *
 * <p>Appended as a single JSON line to
 * {@code <workdir>/.worktrees/events.jsonl}. Mirrors the Python's
 * {@code log_event(event_type, worktree_name, task_id)} which
 * produces
 * {@code {"type": <type>, "worktree": <name>, "task_id": <id>, "ts": <seconds>}}.
 *
 * <p>Event types:
 * <ul>
 *   <li>{@code "create"} — a new worktree was created</li>
 *   <li>{@code "remove"} — a worktree was removed (optionally forced)</li>
 *   <li>{@code "keep"} — a worktree was kept for manual review</li>
 * </ul>
 *
 * <p>{@code taskId} is empty for {@code remove}/{@code keep} events
 * (no task-level binding is recorded). The Python uses
 * {@code task_id=""} as a default; we use {@code null} for clarity
 * (Jackson omits nulls by default, but
 * {@link JsonInclude.Include#ALWAYS} forces them through so the
 * output matches the Python's shape).
 */
public record WorktreeEvent(
        @JsonInclude(JsonInclude.Include.ALWAYS) String type,
        @JsonInclude(JsonInclude.Include.ALWAYS) String worktree,
        @JsonInclude(JsonInclude.Include.ALWAYS) String taskId,
        double ts) {
}
