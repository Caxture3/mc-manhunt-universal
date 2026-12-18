package com.caxture.manhuntuniversal.recovery.store;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/** Flat, private object directory. Logical keys never become filesystem paths. */
final class RecoveryObjects {
    static final int MAX_BYTES = 256 * 1024 * 1024;
    static final int HASH_BYTES = 32;
    private static final int BUFFER = 64 * 1024;
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{64}\\.z");
    private static final Pattern TEMP = Pattern.compile("mhu-[0-9]+\\.tmp");
    private final Path dir;
    // One serial owner. Count newly published files once, reconcile on the next sweep.
    private long measuredBytes = -1;

    RecoveryObjects(Path root) {
        dir = root.resolve("objects");
    }

    record Ref(String hash, int length) {
        void write(DataOutputStream out) throws IOException {
            out.write(HexFormat.of().parseHex(hash));
            out.writeInt(length);
        }

        static Ref read(DataInputStream in, int limit) throws IOException {
            byte[] hash = new byte[HASH_BYTES];
            in.readFully(hash);
            int length = in.readInt();
            if (length < 0 || length > limit) throw new IOException("Invalid recovery object size");
            return new Ref(HexFormat.of().formatHex(hash), length);
        }
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static boolean present(Path path, boolean directory) throws IOException {
        try {
            BasicFileAttributes attr = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (attr.isOther() || attr.isSymbolicLink() || (directory ? !attr.isDirectory() : !attr.isRegularFile())) {
                throw new IOException("Unexpected recovery path type: " + path);
            }
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    static void ensureDirectory(Path path) throws IOException {
        if (!present(path, true)) Files.createDirectories(path);
    }

    static void publish(Path temp, Path destination) throws IOException {
        try (FileChannel channel = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
        Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING);
        // Windows does not support opening a directory as a FileChannel.
        try (FileChannel channel = FileChannel.open(destination.getParent())) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // The atomic rename has already committed.
        }
    }

    private Path path(Ref ref) { return dir.resolve(ref.hash + ".z"); }

    Ref put(byte[] data) throws IOException {
        if (data.length > MAX_BYTES) throw new IOException("Recovery object too large");
        ensureDirectory(dir);
        Ref ref = new Ref(HexFormat.of().formatHex(digest().digest(data)), data.length);
        if (present(path(ref), false)) {
            copy(ref, OutputStream.nullOutputStream());
            return ref;
        }
        return put(() -> new ByteArrayInputStream(data));
    }

    Ref put(RecoveryStore.Source source) throws IOException {
        ensureDirectory(dir);
        Path temp = Files.createTempFile(dir, "mhu-", ".tmp");
        try {
            MessageDigest hash = digest();
            int length = 0;
            try (InputStream in = source.open();
                 OutputStream file = new BufferedOutputStream(Files.newOutputStream(temp), BUFFER);
                 OutputStream out = new DigestOutputStream(new DeflaterOutputStream(file), hash)) {
                byte[] buffer = new byte[BUFFER];
                for (int n; (n = in.read(buffer)) != -1; ) {
                    if (n == 0 || n > MAX_BYTES - length) throw new IOException("Invalid recovery object size");
                    out.write(buffer, 0, n);
                    length += n;
                }
            }
            Ref ref = new Ref(HexFormat.of().formatHex(hash.digest()), length);
            if (present(path(ref), false)) {
                copy(ref, OutputStream.nullOutputStream());
            } else {
                long size = measuredBytes < 0 ? 0 : Files.size(temp);
                publish(temp, path(ref));
                if (measuredBytes >= 0) measuredBytes += size;
            }
            return ref;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    byte[] read(Ref ref) throws IOException {
        try (VerifiedInput in = open(ref)) {
            byte[] data = new byte[ref.length];
            new DataInputStream(new DigestInputStream(in, in.hash)).readFully(data);
            in.check(ref);
            return data;
        }
    }

    void copy(Ref ref, OutputStream out) throws IOException {
        try (VerifiedInput in = open(ref)) {
            int remaining = ref.length;
            byte[] buffer = new byte[Math.min(remaining, BUFFER)];
            while (remaining > 0) {
                int n = in.read(buffer, 0, Math.min(remaining, BUFFER));
                if (n < 0) throw new IOException("Truncated recovery object: " + ref.hash);
                in.hash.update(buffer, 0, n);
                out.write(buffer, 0, n);
                remaining -= n;
            }
            in.check(ref);
        }
    }

    private VerifiedInput open(Ref ref) throws IOException {
        if (!present(dir, true) || !present(path(ref), false)
                || Files.size(path(ref)) > ref.length + 1024 * 1024L) {
            throw new IOException("Missing or oversized recovery object: " + ref.hash);
        }
        return new VerifiedInput(Files.newInputStream(path(ref), NOFOLLOW_LINKS));
    }

    private static final class VerifiedInput extends InflaterInputStream {
        private final MessageDigest hash = digest();

        VerifiedInput(InputStream in) { super(new BufferedInputStream(in)); }

        void check(Ref ref) throws IOException {
            if (read() != -1 || !inf.finished() || inf.getRemaining() != 0 || in.read() != -1
                    || !HexFormat.of().formatHex(hash.digest()).equals(ref.hash)) {
                throw new IOException("Corrupt recovery object: " + ref.hash);
            }
        }
    }

    long bytes() throws IOException {
        if (measuredBytes < 0) scan(null);
        return measuredBytes;
    }

    /** Only own files are counted or removed, without following links. */
    void scan(Set<String> keep) throws IOException {
        measuredBytes = -1;
        if (!present(dir, true)) {
            measuredBytes = 0;
            return;
        }
        long total = 0;
        try (var files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!OBJECT.matcher(name).matches() && !TEMP.matcher(name).matches()) continue;
                var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (!attributes.isRegularFile()) continue;
                if (keep == null || keep.contains(name)) total += attributes.size();
                else Files.deleteIfExists(file);
            }
        }
        measuredBytes = total;
    }
}
