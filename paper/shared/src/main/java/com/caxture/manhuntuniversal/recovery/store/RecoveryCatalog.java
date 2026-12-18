package com.caxture.manhuntuniversal.recovery.store;

import com.caxture.manhuntuniversal.recovery.store.RecoveryObjects.Ref;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The sole commit point for history, the pin and the in-progress restoration marker. */
record RecoveryCatalog(UUID match, boolean finished, List<Version> history, Ref safety) {
    record Version(Instant at, Ref index) {}

    static final int KEEP = 5;
    private static final int FORMAT = 0x4D485201; // MHR, version 1
    private static final int MAX_BYTES = 512;

    RecoveryCatalog withSafety(Ref ref) { return new RecoveryCatalog(match, finished, history, ref); }

    static RecoveryCatalog read(Path path) throws IOException {
        if (!RecoveryObjects.present(path.getParent(), true) || !RecoveryObjects.present(path, false)) {
            if (RecoveryObjects.present(path.getParent().resolve("objects"), true)) {
                throw new IOException("Recovery catalog missing from existing store");
            }
            return new RecoveryCatalog(null, false, List.of(), null);
        }
        byte[] data;
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            data = input.readNBytes(MAX_BYTES + 1);
        }
        int size = data.length - RecoveryObjects.HASH_BYTES;
        if (size <= 0 || data.length > MAX_BYTES || !MessageDigest.isEqual(
                RecoveryObjects.digest().digest(Arrays.copyOf(data, size)), Arrays.copyOfRange(data, size, data.length))) {
            throw new IOException("Invalid recovery catalog checksum or size");
        }
        try (var in = new DataInputStream(new ByteArrayInputStream(data, 0, size))) {
            if (in.readInt() != FORMAT) throw new IOException("Unsupported recovery catalog");
            int flags = in.readUnsignedByte();
            if (flags > 7) throw new IOException("Unknown recovery flags");
            UUID match = (flags & 1) != 0 ? new UUID(in.readLong(), in.readLong()) : null;
            boolean finished = (flags & 2) != 0;
            int count = in.readUnsignedByte();
            if (count > (finished ? 1 : KEEP) || (match == null && (finished || count != 0))) {
                throw new IOException("Invalid recovery history");
            }
            List<Version> history = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                long second = in.readLong();
                int nanos = in.readInt();
                if (nanos < 0 || nanos >= 1_000_000_000) throw new IOException("Invalid recovery timestamp");
                Instant at = Instant.ofEpochSecond(second, nanos);
                if (i > 0 && at.isBefore(history.getLast().at)) throw new IOException("Unordered recovery history");
                history.add(new Version(at, Ref.read(in, RecoveryIndex.MAX_BYTES)));
            }
            Ref safety = (flags & 4) != 0 ? Ref.read(in, RecoveryIndex.MAX_BYTES) : null;
            if (in.read() != -1) throw new IOException("Unexpected recovery catalog data");
            return new RecoveryCatalog(match, finished, history, safety);
        } catch (DateTimeException e) {
            throw new IOException("Invalid recovery timestamp", e);
        }
    }

    void publish(Path path) throws IOException {
        var data = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(data)) {
            out.writeInt(FORMAT);
            out.writeByte((match == null ? 0 : 1) | (finished ? 2 : 0) | (safety == null ? 0 : 4));
            if (match != null) {
                out.writeLong(match.getMostSignificantBits());
                out.writeLong(match.getLeastSignificantBits());
            }
            out.writeByte(history.size());
            for (Version version : history) {
                out.writeLong(version.at.getEpochSecond());
                out.writeInt(version.at.getNano());
                version.index.write(out);
            }
            if (safety != null) safety.write(out);
            out.write(RecoveryObjects.digest().digest(data.toByteArray()));
        }
        RecoveryObjects.ensureDirectory(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "mhu-", ".tmp");
        try {
            Files.write(temp, data.toByteArray());
            RecoveryObjects.publish(temp, path);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
