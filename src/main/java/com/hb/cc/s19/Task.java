package com.hb.cc.s19;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * A single task in the persistent task graph.
 *
 * <p>Mirrors the Python teaching example's {@code @dataclass Task}:
 * <pre>
 * @dataclass
 * class Task:
 *     id: str
 *     subject: str
 *     description: str
 *     status: str          # pending | in_progress | completed
 *     owner: str | None    # Agent name (multi-agent scenarios)
 *     blockedBy: list[str] # Dependency task IDs
 *     worktree: str | None # s18: bound worktree name (optional)
 * </pre>
 *
 * <p>Java port notes:
 * <ul>
 *   <li>Implements a record for immutability + auto-generated accessors.</li>
 *   <li>Status is an {@link Status} enum (not a free string) — same set
 *       of values, but type-checked.</li>
 *   <li>{@code blockedBy} is defensively copied in the compact constructor
 *       so external mutation can't affect the task.</li>
 *   <li>{@link JsonInclude.Include#ALWAYS} on every component so JSON
 *       output always carries all seven fields, even when {@code owner}
 *       or {@code worktree} is null (matches Python's {@code asdict}
 *       behaviour).</li>
 * </ul>
 */
public record Task(
        @JsonInclude(JsonInclude.Include.ALWAYS) String id,
        @JsonInclude(JsonInclude.Include.ALWAYS) String subject,
        @JsonInclude(JsonInclude.Include.ALWAYS) String description,
        @JsonInclude(JsonInclude.Include.ALWAYS) Status status,
        @JsonInclude(JsonInclude.Include.ALWAYS) String owner,
        @JsonInclude(JsonInclude.Include.ALWAYS) List<String> blockedBy,
        @JsonInclude(JsonInclude.Include.ALWAYS) String worktree) {

    public enum Status {
        PENDING, IN_PROGRESS, COMPLETED
    }

    public Task {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id is required");
        }
        if (subject == null) {
            throw new IllegalArgumentException("subject is required");
        }
        if (status == null) {
            status = Status.PENDING;
        }
        if (owner != null && owner.isBlank()) {
            owner = null;
        }
        if (blockedBy == null) {
            blockedBy = List.of();
        } else {
            blockedBy = List.copyOf(blockedBy);
        }
        // s18: worktree is a slug (e.g. "auth-refactor") or null.
        // Blank is normalized to null for consistency with owner.
        if (worktree != null && worktree.isBlank()) {
            worktree = null;
        }
    }

    /**
     * Backwards-compatible constructor for tests and call sites
     * written before {@code worktree} was added (s18). The new field
     * defaults to {@code null}.
     */
    public Task(String id, String subject, String description, Status status,
                String owner, List<String> blockedBy) {
        this(id, subject, description, status, owner, blockedBy, null);
    }
}
