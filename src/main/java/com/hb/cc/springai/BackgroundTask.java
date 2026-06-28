package com.hb.cc.springai;

import java.util.Objects;

/**
 * A single in-flight (or recently completed) background task.
 *
 * <p>Mirrors the Python teaching example's per-task entry in
 * {@code background_tasks: dict[str, dict]}. The status flips from
 * {@link Status#RUNNING} to {@link Status#COMPLETED} when the
 * worker thread finishes.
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

    public String toolUseId() { return toolUseId; }
    public String command() { return command; }
    public Status status() { return status; }

    public void markCompleted() { this.status = Status.COMPLETED; }
}
