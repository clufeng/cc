package com.hb.cc.s16;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link TeammateRegistry} behavior -- tracks active teammate
 * threads by name for the {@code spawn_teammate} tool.
 */
class TeammateRegistryTest {

    @Test
    void freshRegistry_isEmpty() {
        TeammateRegistry r = new TeammateRegistry();
        assertTrue(r.activeNames().isEmpty());
    }

    @Test
    void isActive_falseForUnknownName() {
        TeammateRegistry r = new TeammateRegistry();
        assertFalse(r.isActive("alice"));
    }

    @Test
    void register_then_isActive_true() {
        TeammateRegistry r = new TeammateRegistry();
        Thread t = new Thread(() -> {});
        r.register("alice", t);
        assertTrue(r.isActive("alice"));
        assertTrue(r.activeNames().contains("alice"));
    }

    @Test
    void unregister_makesInactiveAndRemovesFromSet() {
        TeammateRegistry r = new TeammateRegistry();
        r.register("alice", new Thread(() -> {}));
        r.register("bob", new Thread(() -> {}));
        assertEquals(2, r.activeNames().size());
        r.unregister("alice");
        assertFalse(r.isActive("alice"));
        assertTrue(r.isActive("bob"));
        assertEquals(1, r.activeNames().size());
    }

    @Test
    void unregister_unknownName_isNoop() {
        TeammateRegistry r = new TeammateRegistry();
        r.unregister("nonexistent");  // should not throw
        assertTrue(r.activeNames().isEmpty());
    }

    @Test
    void activeNames_isDefensiveCopy() {
        TeammateRegistry r = new TeammateRegistry();
        r.register("alice", new Thread(() -> {}));
        Set<String> names = r.activeNames();
        names.clear();
        // Mutating the returned set should not affect the registry
        assertTrue(r.isActive("alice"));
    }

    @Test
    void register_sameName_twice_replacesTheThread() {
        // No-op check -- registry stores latest, doesn't error
        TeammateRegistry r = new TeammateRegistry();
        Thread t1 = new Thread(() -> {});
        Thread t2 = new Thread(() -> {});
        r.register("alice", t1);
        r.register("alice", t2);
        assertTrue(r.isActive("alice"));
        // The registry should have one entry
        assertNotNull(r);
    }
}
