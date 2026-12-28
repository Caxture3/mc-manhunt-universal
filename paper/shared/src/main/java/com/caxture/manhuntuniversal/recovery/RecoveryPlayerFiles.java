package com.caxture.manhuntuniversal.recovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Only canonical UUID filenames in the three native player directories are managed. */
final class RecoveryPlayerFiles {
    private static final String LAYOUT = "players/layout";
    private static final int MAX_BYTES = 64 << 20;
    private final Map<Kind, Path> dirs;

    enum Kind {
        DATA("data", ".dat"), OLD("old", ".dat_old"), ADVANCEMENTS("advancements", ".json"), STATS("stats", ".json");
        final String prefix;
        final String suffix;

        Kind(String name, String suffix) {
            this.prefix = "players/" + name + "/";
            this.suffix = suffix;
        }
    }

    record Entry(Kind kind, UUID id) {
        String key() { return kind.prefix + id; }
        String filename() { return id + kind.suffix; }
    }

    RecoveryPlayerFiles(Path data, Path advancements, Path stats) {
        dirs = Map.of(Kind.DATA, data, Kind.OLD, data, Kind.ADVANCEMENTS, advancements, Kind.STATS, stats);
    }

    static void visit(Map<String, byte[]> data, BiConsumer<Entry, byte[]> consumer) {
        if (!Arrays.equals(new byte[]{1}, data.get(LAYOUT))) {
            throw new IllegalArgumentException("Missing or invalid player baseline");
        }
        for (var item : data.entrySet()) {
            String key = item.getKey();
            if (!key.startsWith("players/") || key.equals(LAYOUT)) continue;
            Kind kind = Arrays.stream(Kind.values()).filter(k -> key.startsWith(k.prefix)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown player key " + key));
            Entry entry = new Entry(kind, UUID.fromString(key.substring(kind.prefix.length())));
            byte[] bytes = item.getValue();
            if (!entry.key().equals(key) || bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
                throw new IllegalArgumentException("Invalid player file " + key);
            }
            consumer.accept(entry, bytes);
        }
    }

    private Map<Entry, Path> existing() throws IOException {
        Map<Entry, Path> paths = new HashMap<>();
        for (Kind kind : Kind.values()) {
            Path dir = dirs.get(kind);
            if (Files.isSymbolicLink(dir.getParent()) || Files.isSymbolicLink(dir)) {
                throw new IOException("Unsafe player directory " + dir);
            }
            if (Files.notExists(dir, NOFOLLOW_LINKS)) continue;
            try (var list = Files.newDirectoryStream(dir, "*" + kind.suffix)) {
                for (Path path : list) {
                    String name = path.getFileName().toString();
                    if (name.length() != 36 + kind.suffix.length()) continue;
                    UUID id;
                    try { id = UUID.fromString(name.substring(0, 36)); }
                    catch (IllegalArgumentException unrelated) { continue; }
                    Entry entry = new Entry(kind, id);
                    if (!name.equals(entry.filename())) continue;
                    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw new IOException("Unsafe player file " + path);
                    paths.put(entry, path);
                }
            }
        }
        return paths;
    }

    void readInto(Map<String, byte[]> out) throws IOException {
        out.put(LAYOUT, new byte[]{1});
        for (var file : existing().entrySet()) {
            Path path = file.getValue();
            if (Files.size(path) > MAX_BYTES) throw new IOException("Player file too large " + path);
            out.put(file.getKey().key(), Files.readAllBytes(path));
        }
    }

    void replace(Map<String, byte[]> data) throws IOException {
        Map<Entry, byte[]> wanted = new HashMap<>();
        visit(data, wanted::put);
        Map<Entry, Path> stale = existing();
        for (var item : wanted.entrySet()) {
            Entry entry = item.getKey();
            Path existing = stale.remove(entry);
            if (existing != null && Files.size(existing) == item.getValue().length
                    && Arrays.equals(Files.readAllBytes(existing),item.getValue())) continue;
            Path dir = dirs.get(entry.kind());
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, "mhu-player-", ".tmp");
            try {
                Files.write(temp, item.getValue());
                Files.move(temp, dir.resolve(entry.filename()), ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        // The transaction owner has already committed the safety snapshot. Remove files created
        // after the selected checkpoint, including .dat_old so vanilla cannot resurrect a later state.
        for (Path path : stale.values()) Files.delete(path);
    }
}
