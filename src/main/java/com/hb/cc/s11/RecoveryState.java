package com.hb.cc.s11;

/**
 * Per-loop recovery state — counters and model switch that the
 * AgentLoop uses to coordinate the three recovery paths.
 *
 * <p>Mirrors the Python {@code RecoveryState} class exactly:
 * <ul>
 *   <li>{@link #hasEscalated} — track the one-shot 8K → 64K escalation</li>
 *   <li>{@link #recoveryCount} — count continuation-prompt retries</li>
 *   <li>{@link #consecutive529} — track consecutive 529 errors for fallback</li>
 *   <li>{@link #hasAttemptedReactiveCompact} — track the one-shot reactive compact</li>
 *   <li>{@link #currentModel} — primary → fallback on switch</li>
 * </ul>
 */
public final class RecoveryState {

    public boolean hasEscalated = false;
    public int recoveryCount = 0;
    public int consecutive529 = 0;
    public boolean hasAttemptedReactiveCompact = false;
    public String currentModel;

    public RecoveryState(String primaryModel) {
        this.currentModel = primaryModel;
    }

    /**
     * If {@code consecutive529 >= threshold} and {@code fallbackModel}
     * is non-null, switch to it and reset the counter. Returns whether
     * the switch happened.
     */
    public boolean switchToFallback(String fallbackModel, int maxConsecutive529) {
        if (fallbackModel == null) {
            return false;
        }
        if (consecutive529 < maxConsecutive529) {
            return false;
        }
        this.currentModel = fallbackModel;
        this.consecutive529 = 0;
        return true;
    }
}