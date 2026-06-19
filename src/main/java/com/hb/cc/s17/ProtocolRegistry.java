package com.hb.cc.s17;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lead-side correlation table for in-flight protocol requests.
 *
 * <p>Each entry is a {@link ProtocolState}; entries are created when
 * the Lead issues a protocol request (e.g. {@code request_shutdown}
 * or a teammate's {@code submit_plan}) and are removed or
 * transitioned to approved/rejected when a matching response arrives.
 *
 * <p>Concurrency: backed by {@link ConcurrentHashMap} so the registry
 * can be written by {@link ProtocolTools} handlers (Lead side, single
 * thread) and read/written by {@code AgentLoop.consumeInbox} (Lead
 * side, same thread) without external locking. The Python uses a
 * single global dict; Java's CHM is the equivalent safe-by-default
 * choice.
 *
 * <p>The {@link #matchResponse} operation is the single non-trivial
 * behavior: it atomically transitions {@code pending} →
 * {@code approved}/{@code rejected}, validates the response type
 * matches the request type, and ignores duplicates (idempotent).
 */
public final class ProtocolRegistry {

    private final ConcurrentHashMap<String, ProtocolState> pending = new ConcurrentHashMap<>();

    public ProtocolRegistry() {}

    /** Insert or replace the entry for {@code state.requestId()}. */
    public void put(ProtocolState state) {
        pending.put(state.requestId(), state);
    }

    /** @return the current state for the id, or null if absent. */
    public ProtocolState get(String requestId) {
        return pending.get(requestId);
    }

    /** @return true if a state exists for the given id. */
    public boolean exists(String requestId) {
        return pending.containsKey(requestId);
    }

    /** Remove the entry for the id. No-op if not present. */
    public void remove(String requestId) {
        pending.remove(requestId);
    }

    /** Total in-flight (any status) request count. */
    public int size() {
        return pending.size();
    }

    /**
     * Defensive snapshot of currently-pending (unresolved) states.
     * The returned collection is a snapshot; mutating it does not
     * affect the registry.
     */
    public Collection<ProtocolState> pending() {
        Set<ProtocolState> unresolved = new LinkedHashSet<>();
        for (ProtocolState s : pending.values()) {
            if (s.isPending()) unresolved.add(s);
        }
        return Collections.unmodifiableSet(unresolved);
    }

    /**
     * Atomically transition a pending request to {@code approved} or
     * {@code rejected} on receiving a response.
     *
     * <p>No-ops (logs to stderr) when:
     * <ul>
     *   <li>the {@code requestId} is not present in the registry,</li>
     *   <li>the {@code responseType} doesn't match the original
     *       request's type (e.g. shutdown_response for a plan_approval
     *       request), or</li>
     *   <li>the request has already been resolved (duplicate response).</li>
     * </ul>
     *
     * <p><b>Note on {@link ConcurrentHashMap#compute}:</b> returning
     * {@code null} from the remapping function REMOVES the entry. So
     * the no-op cases return {@code current} (unchanged) instead of
     * {@code null}, which keeps the entry in place.
     */
    public void matchResponse(String responseType, String requestId, boolean approve) {
        if (requestId == null) return;
        pending.compute(requestId, (k, current) -> {
            if (current == null) {
                System.err.println("[protocol] unknown request_id: " + requestId);
                return null;  // no entry to remove or change; null OK here
            }
            if (!typeMatches(responseType, current.type())) {
                System.err.println("[protocol] type mismatch: expected "
                        + current.type() + "_response, got " + responseType);
                return current;  // KEEP the entry -- don't remove it
            }
            if (!current.isPending()) {
                System.err.println("[protocol] " + requestId + " already "
                        + current.status() + ", ignoring duplicate");
                return current;  // KEEP the entry -- don't remove it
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