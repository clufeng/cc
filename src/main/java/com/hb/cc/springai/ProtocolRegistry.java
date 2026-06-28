package com.hb.cc.springai;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lead-side correlation table for in-flight protocol requests.
 */
public final class ProtocolRegistry {

    private final ConcurrentHashMap<String, ProtocolState> pending = new ConcurrentHashMap<>();

    public void put(ProtocolState state) {
        pending.put(state.requestId(), state);
    }

    public ProtocolState get(String requestId) {
        return pending.get(requestId);
    }

    public boolean exists(String requestId) {
        return pending.containsKey(requestId);
    }

    public void remove(String requestId) {
        pending.remove(requestId);
    }

    public int size() {
        return pending.size();
    }

    public Collection<ProtocolState> pending() {
        Set<ProtocolState> unresolved = new LinkedHashSet<>();
        for (ProtocolState s : pending.values()) {
            if (s.isPending()) unresolved.add(s);
        }
        return Collections.unmodifiableSet(unresolved);
    }

    public void matchResponse(String responseType, String requestId, boolean approve) {
        if (requestId == null) return;
        pending.compute(requestId, (k, current) -> {
            if (current == null) {
                System.err.println("[protocol] unknown request_id: " + requestId);
                return null;
            }
            if (!typeMatches(responseType, current.type())) {
                System.err.println("[protocol] type mismatch: expected "
                        + current.type() + "_response, got " + responseType);
                return current;
            }
            if (!current.isPending()) {
                System.err.println("[protocol] " + requestId + " already "
                        + current.status() + ", ignoring duplicate");
                return current;
            }
            String newStatus = approve
                    ? ProtocolState.STATUS_APPROVED
                    : ProtocolState.STATUS_REJECTED;
            System.out.println("[protocol] " + current.type() + " "
                    + (approve ? "approved" : "rejected")
                    + " (" + requestId + ")");
            return current.withStatus(newStatus);
        });
    }

    private static boolean typeMatches(String responseType, String requestType) {
        if (responseType == null) return false;
        if (ProtocolState.TYPE_SHUTDOWN.equals(requestType)) {
            return Message.TYPE_SHUTDOWN_RESPONSE.equals(responseType);
        }
        if (ProtocolState.TYPE_PLAN_APPROVAL.equals(requestType)) {
            return Message.TYPE_PLAN_RESPONSE.equals(responseType);
        }
        return false;
    }
}
