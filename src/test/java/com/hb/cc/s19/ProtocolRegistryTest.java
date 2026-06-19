package com.hb.cc.s19;

import org.junit.jupiter.api.Test;

import java.util.Collection;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ProtocolRegistry}.
 *
 * <p>The registry is the Lead-side correlation table for in-flight
 * protocol requests. {@code matchResponse} is the only non-trivial
 * behavior -- it must atomically transition {@code pending} →
 * {@code approved}/{@code rejected}, validate the response type
 * matches the request type, and ignore duplicates.
 */
class ProtocolRegistryTest {

    private static ProtocolState pending(String id, String type) {
        return new ProtocolState(id, type, "lead", "alice",
                "pending", "", 0.0);
    }

    @Test
    void freshRegistry_isEmpty() {
        ProtocolRegistry r = new ProtocolRegistry();
        assertEquals(0, r.size());
        assertFalse(r.exists("req_nope"));
    }

    @Test
    void put_then_exists_returnsTrue() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        assertTrue(r.exists("req_1"));
        assertEquals(1, r.size());
    }

    @Test
    void get_returnsTheState() {
        ProtocolRegistry r = new ProtocolRegistry();
        ProtocolState original = pending("req_1", "shutdown");
        r.put(original);
        ProtocolState fetched = r.get("req_1");
        assertEquals(original.requestId(), fetched.requestId());
        assertEquals("pending", fetched.status());
    }

    @Test
    void get_missingRequest_returnsNull() {
        ProtocolRegistry r = new ProtocolRegistry();
        assertNull(r.get("req_nope"));
    }

    @Test
    void remove_makesExistsFalse() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        r.remove("req_1");
        assertFalse(r.exists("req_1"));
        assertEquals(0, r.size());
    }

    @Test
    void remove_missingRequest_isNoop() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.remove("req_nope");  // no exception
        assertEquals(0, r.size());
    }

    @Test
    void matchResponse_shutdownResponse_approvePendingTransition() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        r.matchResponse("shutdown_response", "req_1", true);
        ProtocolState updated = r.get("req_1");
        assertEquals("approved", updated.status());
        assertFalse(updated.isPending());
    }

    @Test
    void matchResponse_shutdownResponse_rejectPendingTransition() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        r.matchResponse("shutdown_response", "req_1", false);
        assertEquals("rejected", r.get("req_1").status());
    }

    @Test
    void matchResponse_planApprovalResponse_approve() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_2", "plan_approval"));
        r.matchResponse("plan_approval_response", "req_2", true);
        assertEquals("approved", r.get("req_2").status());
    }

    @Test
    void matchResponse_unknownRequestId_isNoop() {
        ProtocolRegistry r = new ProtocolRegistry();
        // Should not throw -- just log to stderr and move on
        r.matchResponse("shutdown_response", "req_does_not_exist", true);
        assertEquals(0, r.size());
    }

    @Test
    void matchResponse_typeMismatch_isNoop() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        // Send a plan_approval_response but the request was shutdown -- mismatch
        r.matchResponse("plan_approval_response", "req_1", true);
        // Status unchanged
        assertEquals("pending", r.get("req_1").status());
    }

    @Test
    void matchResponse_duplicate_isNoop() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        r.matchResponse("shutdown_response", "req_1", true);
        // Second response should be ignored
        r.matchResponse("shutdown_response", "req_1", false);
        assertEquals("approved", r.get("req_1").status());
    }

    @Test
    void pending_returnsOnlyUnresolvedStates() {
        ProtocolRegistry r = new ProtocolRegistry();
        r.put(pending("req_1", "shutdown"));
        r.put(pending("req_2", "plan_approval"));
        r.put(pending("req_3", "shutdown"));
        r.matchResponse("shutdown_response", "req_1", true);

        Collection<ProtocolState> unresolved = r.pending();
        assertEquals(2, unresolved.size());
        // req_1 should not be in the result
        boolean found1 = unresolved.stream()
                .anyMatch(s -> s.requestId().equals("req_1"));
        assertFalse(found1);
    }

    @Test
    void pending_emptyRegistry_returnsEmpty() {
        ProtocolRegistry r = new ProtocolRegistry();
        assertTrue(r.pending().isEmpty());
    }
}