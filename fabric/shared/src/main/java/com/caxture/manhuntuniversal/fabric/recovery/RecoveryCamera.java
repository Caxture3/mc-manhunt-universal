package com.caxture.manhuntuniversal.fabric.recovery;

import java.time.Duration;

/** Client-thread only. A missed unlock (for example a plugin reload) must expire. */
public final class RecoveryCamera {
    private static final long LEASE = Duration.ofSeconds(5).toNanos();
    private static boolean locked;
    private static long lastHeartbeat;

    private RecoveryCamera() {}

    public static void update(boolean freeze) {
        update(freeze, System.nanoTime());
    }

    public static boolean locked() {
        return locked(System.nanoTime());
    }

    static void update(boolean freeze, long now) {
        locked = freeze;
        lastHeartbeat = now;
    }

    static boolean locked(long now) {
        if (locked && now - lastHeartbeat >= LEASE) locked = false;
        return locked;
    }
}
