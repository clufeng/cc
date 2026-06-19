package com.hb.cc.s17;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ProtocolState}.
 *
 * <p>The record is immutable; the only logic is the constructor
 * defaults and {@link ProtocolState#withStatus(String)}.
 */
class ProtocolStateTest {

    @Test
    void constructor_requiredFields_holdsValues() {
        ProtocolState s = new ProtocolState(
                "req_123", "shutdown", "lead", "alice",
                "pending", "", 0.0);
        assertEquals("req_123", s.requestId());
        assertEquals("shutdown", s.type());
        assertEquals("lead", s.sender());
        assertEquals("alice", s.target());
        assertEquals("pending", s.status());
        assertEquals("", s.payload());
        assertEquals(0.0, s.createdAt());
    }

    @Test
    void isPending_trueWhenStatusIsPending() {
        ProtocolState s = new ProtocolState(
                "req_1", "plan_approval", "alice", "lead",
                "pending", "do X", 0.0);
        assertTrue(s.isPending());
    }

    @Test
    void isPending_falseWhenApprovedOrRejected() {
        ProtocolState approved = new ProtocolState(
                "req_1", "plan_approval", "alice", "lead",
                "approved", "do X", 0.0);
        ProtocolState rejected = new ProtocolState(
                "req_2", "plan_approval", "alice", "lead",
                "rejected", "do X", 0.0);
        assertFalse(approved.isPending());
        assertFalse(rejected.isPending());
    }

    @Test
    void withStatus_returnsNewRecordWithDifferentStatus() {
        ProtocolState original = new ProtocolState(
                "req_1", "shutdown", "lead", "alice",
                "pending", "", 100.0);
        ProtocolState updated = original.withStatus("approved");
        // New record -- different identity
        assertNotSame(original, updated);
        // Original unchanged (records are immutable)
        assertEquals("pending", original.status());
        // New record has the new status
        assertEquals("approved", updated.status());
        // Other fields preserved
        assertEquals("req_1", updated.requestId());
        assertEquals("shutdown", updated.type());
    }
}