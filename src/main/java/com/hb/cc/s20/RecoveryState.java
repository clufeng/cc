package com.hb.cc.s20;

/**
 * s20: Per-turn error-recovery state — tracks whether the model
 * call has been retried, escalated, or fallen back to a different
 * model. Mutated in place by {@link Recovery#withRetry}.
 *
 * <p>Mirrors the Python teaching example's
 * {@code recovery_state = RecoveryState()} object that holds
 * {@code has_escalated}, {@code recovery_count},
 * {@code consecutive_529}, and {@code has_attempted_reactive_compact}.
 */
public final class RecoveryState {

    public boolean hasEscalated;
    public int recoveryCount;
    public int consecutive529;
    public boolean hasAttemptedReactiveCompact;
    public String currentModel;

    public RecoveryState(String primaryModel) {
        this.currentModel = primaryModel;
    }
}
