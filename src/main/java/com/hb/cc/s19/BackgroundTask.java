package com.hb.cc.s19;

import java.util.Objects;

/**
 * A single in-flight (or recently completed) background task.
 *
 * <p>Mirrors the Python teaching example's per-task entry in
 * {@code background_tasks: dict[str, dict]}. The dict holds
 * {@code {tool_use_id, command, status}}; this class wraps the same
 * three fields with proper typing.
 *
 * <p>Mutability: the {@link #status} field flips from
 * {@link Status#RUNNING} to {@link Status#COMPLETED} when the worker
 * thread finishes. Declared {@code volatile} so the agent-loop
 * thread sees the worker's write without locking.
 */
public final class BackgroundTask {

    public enum Status { RUNNING, COMPLETED }

    private final String toolUseId;
    private final String command;
    private volatile Status status;

    public BackgroundTask(String toolUseId, String command) {
        this.toolUseId = Objects.requireNonNull(toolUseId, "toolUseId");
        this.command = Objects.requireNonNull(command, "command");
        this.status = Status.RUNNING;
    }

    public String toolUseId() {
        return toolUseId;
    }

    public String command() {
        return command;
    }

    public Status status() {
        return status;
    }

    /** Worker thread calls this once it has produced a result. */
    public void markCompleted() {
        this.status = Status.COMPLETED;
    }
}
