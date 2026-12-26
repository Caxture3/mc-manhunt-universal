package com.caxture.manhuntuniversal.recovery.store;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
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
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{64}\\.(?:z|pack)");
    private static final Pattern TEMP = Pattern.compile("mhu-[0-9]+\\.tmp");
    private final Path dir;
    // One serial owner. Count newly published files once, reconcile on the next sweep.
    private long measuredBytes = -1;

    RecoveryObjects(Path root) {
        dir = root.resolve("objects");
    }

    record Slice(String pack, int offset, int size) {}
    record Ref(String hash, int length, Slice slice) {
        Ref(String hash, int length) { this(hash, length, null); }
        String fileName() { return slice == null ? hash + ".z" : slice.pack + ".pack"; }
        boolean sameContent(Ref other) {
            return other != null && length == other.length && hash.equals(other.hash);
        }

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

    private Path path(Ref ref) { return dir.resolve(ref.fileName()); }

    // A pack is published once. The authenticated index points at independent zlib streams,
    // so loading one chunk never requires decompressing its neighbours.
    private record Range(int offset, int size) {}
    private final Map<String, Ref> packed = new HashMap<>();
    private static String hash(byte[] data) { return HexFormat.of().formatHex(digest().digest(data)); }

    void remember(Ref ref) {
        if (ref.slice != null) packed.put(ref.hash,ref);
    }

    Map<String, Ref> pack(Map<String,byte[]> batch) throws IOException {
        ensureDirectory(dir);
        var result = new HashMap<String,Ref>();
        var streams = new ByteArrayOutputStream();
        var offsets = new HashMap<String,Range>();
        var compressor = new Deflater(Deflater.BEST_SPEED);
        try {
            for (var entry : batch.entrySet()) {
                byte[] data = entry.getValue();
                if (data.length > MAX_BYTES) throw new IOException("Recovery object too large");
                String hash = hash(data);
                Ref ref = packed.getOrDefault(hash,new Ref(hash,data.length));
                if (!offsets.containsKey(hash)) {
                    if (ref.slice != null || present(path(ref),false)) {
                        copy(ref,OutputStream.nullOutputStream());
                    } else {
                        int start = streams.size();
                        compressor.reset();
                        var out = new DeflaterOutputStream(streams,compressor,8192);
                        out.write(data);
                        out.finish();
                        offsets.put(hash,new Range(start,streams.size()-start));
                    }
                }
                result.put(entry.getKey(),ref);
            }
        } finally {
            compressor.end();
        }
        if (!offsets.isEmpty()) {
            byte[] bytes = streams.toByteArray();
            String id = hash(bytes);
            Path destination = dir.resolve(id + ".pack");
            Path temp = Files.createTempFile(dir,"mhu-",".tmp");
            try {
                Files.write(temp,bytes);
                long old = present(destination,false) ? Files.size(destination) : 0;
                publish(temp,destination);
                if (measuredBytes >= 0) measuredBytes += bytes.length - old;
            } finally {
                Files.deleteIfExists(temp);
            }
            result.replaceAll((key,ref) -> {
                Range slice = offsets.get(ref.hash);
                if (slice == null) return ref;
                Ref item = new Ref(ref.hash,ref.length,new Slice(id,slice.offset,slice.size));
                remember(item);
                return item;
            });
        }
        return result;
    }

    Ref put(byte[] data) throws IOException { return put(data,true); }

    // Catalog pointers always refer to standalone zlib indexes, including for v1 readers.
    Ref putIndex(byte[] data) throws IOException { return put(data,false); }

    private Ref put(byte[] data, boolean allowPack) throws IOException {
        if (data.length > MAX_BYTES) throw new IOException("Recovery object too large");
        ensureDirectory(dir);
        String id = hash(data);
        Ref ref = new Ref(id,data.length);
        if (allowPack) ref = packed.getOrDefault(id,ref);
        if (ref.slice != null || present(path(ref), false)) {
            copy(ref, OutputStream.nullOutputStream());
            return ref;
        }
        return put(() -> new ByteArrayInputStream(data),allowPack);
    }

    Ref put(RecoveryStore.Source source) throws IOException { return put(source,true); }

    private Ref put(RecoveryStore.Source source, boolean allowPack) throws IOException {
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
            String id = HexFormat.of().formatHex(hash.digest());
            Ref ref = new Ref(id,length);
            if (allowPack) ref = packed.getOrDefault(id,ref);
            if (ref.slice != null || present(path(ref), false)) {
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
        copy(ref,out,open(ref),new byte[Math.min(ref.length,BUFFER)]);
    }

    private static void copy(Ref ref, OutputStream out, VerifiedInput stream, byte[] buffer) throws IOException {
        try (VerifiedInput in = stream) {
            int remaining = ref.length;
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

    // Verify every referenced stream, opening each pack only once. Keep the read buffer
    // bounded independently of the total size of the archive.
    void verifyAll(java.util.Collection<Ref> refs) throws IOException {
        var grouped = new HashMap<String,java.util.List<Ref>>();
        byte[] buffer = new byte[BUFFER];
        var sink = OutputStream.nullOutputStream();
        for (Ref ref : new java.util.HashSet<>(refs)) {
            if (ref.slice == null) copy(ref,sink,open(ref),buffer);
            else grouped.computeIfAbsent(ref.slice.pack,k -> new java.util.ArrayList<>()).add(ref);
        }
        for (var group : grouped.values()) {
            Path file = path(group.getFirst());
            if (!present(dir,true) || !present(file,false)) throw new IOException("Missing recovery pack");
            try (FileChannel channel = FileChannel.open(file,NOFOLLOW_LINKS)) {
                group.sort(java.util.Comparator.comparingInt(ref -> ref.slice.offset));
                for (Ref ref : group) copy(ref,sink,openSlice(ref,channel),buffer);
            }
        }
    }

    private static VerifiedInput openSlice(Ref ref, FileChannel file) throws IOException {
        Slice range = ref.slice;
        if (range.offset < 0 || range.size <= 0 || range.size > ref.length + 1024 * 1024L
                || (long)range.offset + range.size > file.size()) throw new IOException("Invalid recovery pack range");
        var bytes = java.nio.ByteBuffer.allocate(range.size);
        file.position(range.offset);
        while (bytes.hasRemaining()) if (file.read(bytes) <= 0) throw new IOException("Truncated recovery pack");
        return new VerifiedInput(new ByteArrayInputStream(bytes.array()));
    }

    private VerifiedInput open(Ref ref) throws IOException {
        if (!present(dir, true) || !present(path(ref), false))
            throw new IOException("Missing recovery object: " + ref.hash);
        if (ref.slice != null) {
            try (FileChannel file = FileChannel.open(path(ref), NOFOLLOW_LINKS)) {
                return openSlice(ref,file);
            }
        }
        if (Files.size(path(ref)) > ref.length + 1024 * 1024L) {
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
        if (keep != null) packed.values().removeIf(ref -> !keep.contains(ref.fileName()));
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
