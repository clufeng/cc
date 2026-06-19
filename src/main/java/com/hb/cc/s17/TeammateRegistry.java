package com.hb.cc.s17;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active teammate threads by name.
 *
 * <p>Used by the Lead's {@code spawn_teammate} tool to:
 * <ul>
 *   <li>Enforce name uniqueness (a second spawn of the same name
 *       returns an error string instead of starting a duplicate
 *       thread).</li>
 *   <li>Provide a {@link #activeNames()} snapshot for diagnostics.</li>
 * </ul>
 *
 * <p>Concurrency: backed by {@link ConcurrentHashMap} so reads
 * (isActive, activeNames) and writes (register, unregister) are
 * safe to call from any thread. The Python uses
 * {@code dict[str, bool]} guarded by the GIL; we use CHM for the
 * same effect.
 *
 * <p>The stored {@link Thread} reference is informational --
 * teammates run in daemon threads and aren't joined on shutdown
 * (matching the Python). It exists so future versions could
 * implement {@code joinAll} for graceful shutdown (s16: team
 * protocols).
 */
public final class TeammateRegistry {

    private final ConcurrentHashMap<String, Thread> active = new ConcurrentHashMap<>();

    public TeammateRegistry() {}

    /** True if a teammate with this name is currently registered. */
    public boolean isActive(String name) {
        return active.containsKey(name);
    }

    /**
     * Register a teammate thread under {@code name}. If a teammate
     * with the same name is already active, replaces the entry
     * (the caller is expected to have checked {@link #isActive}
     * first and returned an error -- this method is the
     * unconditional store).
     */
    public void register(String name, Thread thread) {
        active.put(name, thread);
    }

    /** Remove a teammate from the registry. No-op if not present. */
    public void unregister(String name) {
        active.remove(name);
    }

    /**
     * Defensive copy of the current active-name set. The returned
     * set is mutable but does not reflect subsequent changes to
     * the registry (snapshot semantics).
     */
    public Set<String> activeNames() {
        return new java.util.LinkedHashSet<>(active.keySet());
    }

    /** Number of currently-active teammates. */
    public int size() {
        return active.size();
    }
}
