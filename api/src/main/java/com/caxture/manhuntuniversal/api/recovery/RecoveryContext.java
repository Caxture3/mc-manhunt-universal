package com.caxture.manhuntuniversal.api.recovery;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Capture uses the current session for both IDs. Other stages identify the saved and replacement sessions. */
public record RecoveryContext(UUID oldSessionId, UUID newSessionId, Instant savedAt, Stage stage, int countdownSeconds) {
    public enum Stage { CAPTURE, VALIDATE, PREPARING, RESTORE, RESTORED, RESUMED, UNDO, FAILED }

    public RecoveryContext {
        Objects.requireNonNull(oldSessionId);
        Objects.requireNonNull(newSessionId);
        Objects.requireNonNull(savedAt);
        Objects.requireNonNull(stage);
        if (countdownSeconds < 0) throw new IllegalArgumentException("Negative recovery countdown");
    }
}
