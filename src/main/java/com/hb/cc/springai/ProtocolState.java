package com.hb.cc.springai;

/**
 * One in-flight protocol request's state. Immutable record.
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

    public ProtocolState withStatus(String newStatus) {
        return new ProtocolState(requestId, type, sender, target,
                newStatus, payload, createdAt);
    }
}
