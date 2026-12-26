package com.caxture.manhuntuniversal.recovery;

import java.time.Instant;

/** Capture the cause before the asynchronous finish step replaces the live status. */
final class RecoveryProgress {
    static final String ATTACHING = "Loading Recovery Agent";
    static final String BUILDING = "Building world baseline";
    static final String FIRST = "Waiting for the first snapshot";
    static final String AGENT_PENDING = "Match ended while loading Recovery Agent";
    static final String INCOMPLETE = "Match ended before the world baseline was ready";
    static final String NO_FIRST = "Match ended before the first complete snapshot";
    static final String DISABLED = "Recording was disabled before a complete snapshot was available";
    static final String EXPIRED = "Last snapshot was more than 15 s old at match end";
    static final String MISSING = "No complete snapshot within 15 s";

    private RecoveryProgress() {}

    static String atEnd(String phase, String detail, Instant latest, Instant cutoff, boolean enabled) {
        if ((phase.equals("failed") || phase.equals("unavailable")) && !detail.isBlank()) return detail;
        if (latest != null) return latest.isBefore(cutoff.minusSeconds(15)) ? EXPIRED : MISSING;
        if (!enabled) return DISABLED;
        return switch (detail) {
            case ATTACHING -> AGENT_PENDING;
            case BUILDING -> INCOMPLETE;
            default -> NO_FIRST;
        };
    }
}
