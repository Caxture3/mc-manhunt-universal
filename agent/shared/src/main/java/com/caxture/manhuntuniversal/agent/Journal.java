package com.caxture.manhuntuniversal.agent;

import java.util.*;

/** Bootstrap-visible hook. Never call server code on an I/O thread. */
public final class Journal {
    private static volatile boolean enabled, diskOnly;
    private static final Set<Object> dirty = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Map<Object,Set<Long>> writes = new IdentityHashMap<>();
    private static boolean overflow;
    private static long generation;
    public static void recording(boolean on) {
        synchronized (dirty) {
            dirty.clear();
            writes.clear();
            overflow = false;
            generation++;
            diskOnly = false;
            enabled = on;
        }
    }

    // Preserve the writes since the last tick capture, including any in-flight lease.
    // After settlement only coordinates are needed. Never pin live chunks in the lobby.
    public static void watchWrites(boolean retain) {
        synchronized (dirty) {
            if (!retain || !enabled) {
                writes.clear();
                overflow = retain;
                generation++;
            }
            dirty.clear();
            diskOnly = true;
            enabled = true;
        }
    }

    public static boolean takeWrites(Map<Object,Set<Long>> out, boolean again) {
        synchronized (dirty) {
            boolean complete = enabled && diskOnly && !overflow;
            if (complete) out.putAll(writes);
            if (again) watchWrites(false);
            else recording(false);
            return complete;
        }
    }

    // Avoid retaining unloaded chunk graphs when the worker is saturated.
    public static void changed(Object chunk) {
        if (!enabled || diskOnly) return;
        synchronized (dirty) {
            if (!enabled || diskOnly) return;
            if (dirty.size() >= 16384) overflow = true;
            else dirty.add(chunk);
        }
    }

    public static void writing(Object level, int x, int z) {
        if (!enabled) return;
        synchronized (dirty) {
            if (!enabled) return;
            if (overflow) return;
            if (writes.size() >= 256 && !writes.containsKey(level)) { overflow = true; return; }
            var keys = writes.computeIfAbsent(level, k -> new HashSet<>());
            if (keys.size() >= 65536) overflow = true;
            else keys.add(((long)z << 32) | (x & 0xffffffffL));
        }
    }

    public static long drain(Collection<Object> chunks, Map<Object,Set<Long>> disk) {
        synchronized (dirty) {
            if (overflow) throw new IllegalStateException("Recovery change log overflow");
            chunks.addAll(dirty);
            disk.putAll(writes);
            dirty.clear();
            writes.clear();
            return ++generation;
        }
    }

    // A later save for a slot read off-thread could otherwise leak into an older snapshot.
    public static boolean stable(long lease, Map<Object,Set<Long>> slots) {
        synchronized (dirty) {
            if (!enabled || generation != lease || overflow) return false;
            for (var entry : slots.entrySet()) {
                if (!Collections.disjoint(entry.getValue(), writes.getOrDefault(entry.getKey(), Set.of()))) return false;
            }
            return true;
        }
    }

}
