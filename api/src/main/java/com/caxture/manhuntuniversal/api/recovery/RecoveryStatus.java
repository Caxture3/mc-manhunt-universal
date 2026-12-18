package com.caxture.manhuntuniversal.api.recovery;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Read-only status of the core recovery service. No file names or provider payloads are exposed. */
public record RecoveryStatus(String phase, String detail, Optional<Instant> latest, long bytes, long skips) {
    public RecoveryStatus {
        Objects.requireNonNull(phase);
        Objects.requireNonNull(detail);
        Objects.requireNonNull(latest);
        if (bytes < 0 || skips < 0) throw new IllegalArgumentException("Negative recovery metric");
    }
}
