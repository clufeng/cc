package com.hb.cc.s19;

/**
 * One in-flight protocol request's state. Immutable record; transitions
 * are made by {@link #withStatus(String)}.
 *
 * <p>The {@link #type} field distinguishes the protocol ("shutdown" or
 * "plan_approval"); {@link #status} is the lifecycle field ("pending",
 * "approved", "rejected"). The Lead's {@link ProtocolRegistry} keys
 * these by {@link #requestId} for correlation with incoming responses.
 */
public record ProtocolState(
        String requestId,
        String type,
        String sender,
        String target,
        String status,
        String payload,
        double createdAt) {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_APPROVED = "approved";
    public static final String STATUS_REJECTED = "rejected";

    public static final String TYPE_SHUTDOWN = "shutdown";
    public static final String TYPE_PLAN_APPROVAL = "plan_approval";

    public boolean isPending() {
        return STATUS_PENDING.equals(status);
    }

    /** Return a new record with the given status. Original is unchanged. */
    public ProtocolState withStatus(String newStatus) {
        return new ProtocolState(requestId, type, sender, target,
                newStatus, payload, createdAt);
    }
}