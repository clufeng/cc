package com.hb.cc.springai;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active teammate threads by name.
 */
public final class TeammateRegistry {

    private final ConcurrentHashMap<String, Thread> active = new ConcurrentHashMap<>();

    public boolean isActive(String name) {
        return active.containsKey(name);
    }

    public void register(String name, Thread thread) {
        active.put(name, thread);
    }

    public void unregister(String name) {
        active.remove(name);
    }

    public Set<String> activeNames() {
        return new java.util.LinkedHashSet<>(active.keySet());
    }

    public int size() {
        return active.size();
    }
}
