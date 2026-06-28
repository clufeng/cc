package com.hb.cc.springai;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A single task in the task graph.
 *
 * @param id        unique id like {@code task_<ts>_<4dig>}
 * @param subject   short title
 * @param description full description
 * @param status   PENDING | IN_PROGRESS | COMPLETED
 * @param owner    agent name or null
 * @param blockedBy list of task ids that must complete first
 * @param worktree optional git worktree name bound to this task
 */
public record Task(
        @JsonInclude(JsonInclude.Include.ALWAYS) String id,
        @JsonInclude(JsonInclude.Include.ALWAYS) String subject,
        @JsonInclude(JsonInclude.Include.ALWAYS) String description,
        @JsonInclude(JsonInclude.Include.ALWAYS) Task.Status status,
        String owner,
        @JsonInclude(JsonInclude.Include.ALWAYS) java.util.List<String> blockedBy,
        String worktree) {

    public enum Status { PENDING, IN_PROGRESS, COMPLETED }
}
