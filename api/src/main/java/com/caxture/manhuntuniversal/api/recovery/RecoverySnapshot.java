package com.caxture.manhuntuniversal.api.recovery;

import java.util.Arrays;
import java.util.Objects;

/** Detached provider data. The payload is defensively copied on input and access. */
public record RecoverySnapshot(String id, int version, byte[] bytes) {
    public static final int MAX_BYTES = 1024 * 1024;

    public RecoverySnapshot {
        if (Objects.requireNonNull(id).isBlank() || version <= 0 || bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid recovery snapshot ID, schema version or payload size");
        }
        bytes = bytes.clone();
    }

    @Override public byte[] bytes() { return bytes.clone(); }

    /** Payload size without allocating another copy. */
    public int size() { return bytes.length; }

    @Override public boolean equals(Object other) {
        return other instanceof RecoverySnapshot value && id.equals(value.id)
                && version == value.version && Arrays.equals(bytes, value.bytes);
    }

    @Override public int hashCode() { return Objects.hash(id, version, Arrays.hashCode(bytes)); }

    @Override public String toString() {
        return "RecoverySnapshot[id=" + id + ", version=" + version + ", size=" + bytes.length + "]";
    }
}
