package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.recovery.store.RecoveryStore;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Read-only Anvil input. Restoration always goes through Paper's own storage controller. */
final class RegionIndex {
    private static final Pattern FILE = Pattern.compile("r\\.(-?[0-9]+)\\.(-?[0-9]+)\\.mca");
    static final List<String> KINDS = List.of("region", "entities", "poi");
    private static final int LIMIT = 32 << 20;
    record Slot(UUID world, String kind, int x, int z) {
        String key() { return "chunks/" + world + "/" + kind + "/" + x + "/" + z; }
        static Slot parse(String key) {
            String[] parts = key.split("/");
            if (parts.length != 5 || !parts[0].equals("chunks") || !KINDS.contains(parts[2]))
                throw new IllegalArgumentException(key);
            Slot slot = new Slot(UUID.fromString(parts[1]), parts[2], Integer.parseInt(parts[3]), Integer.parseInt(parts[4]));
            if (!slot.key().equals(key) || Math.abs((long)slot.x) > 1875000 || Math.abs((long)slot.z) > 1875000)
                throw new IllegalArgumentException(key);
            return slot;
        }

        Path file(Path root) {
            return root.resolve(kind).resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
        }

        byte[] read(Path root) throws IOException {
            Path path = file(root);
            if (!Files.exists(path)) return null;
            try (FileChannel in = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                return read(in,path);
            }
        }

        private byte[] read(FileChannel in, Path path) throws IOException {
            if (in.size() == 0) return null;
            int offset = 4 * ((x & 31) + (z & 31) * 32);
            int entry = take(in, offset, 4).getInt();
            if (entry == 0) return null;
            long sector = (entry >>> 8) * 4096L;
            var header = take(in, sector, 5);
            int size = header.getInt() - 1, codec = header.get() & 255;
            if (sector < 8192 || size < 0 || size > LIMIT) throw new IOException("Invalid sector " + path);
            byte[] data;
            if ((codec & 128) != 0) {
                var external = path.resolveSibling("c." + x + "." + z + ".mcc");
                if (Files.size(external) > LIMIT || Files.isSymbolicLink(external)) throw new IOException("Invalid external chunk");
                data = Files.readAllBytes(external);
            } else data = take(in, sector + 5, size).array();
            if (take(in, offset, 4).getInt() != entry) throw new IOException("Concurrent region update " + path);
            var raw = new ByteArrayInputStream(data);
            try (var decoded = switch (codec & 127) {
                case 1 -> new GZIPInputStream(raw);
                case 2 -> new InflaterInputStream(raw);
                case 3 -> raw;
                default -> throw new IOException("Unsupported region codec " + codec);
            }) {
                byte[] bytes = decoded.readNBytes(LIMIT + 1);
                if (bytes.length > LIMIT || bytes.length == 0 || bytes[0] != 10) throw new IOException("Invalid NBT " + key());
                return bytes;
            }
        }
    }

    @FunctionalInterface
    interface SlotReader { void accept(Slot slot, byte[] data) throws IOException; }

    // Input can be in journal or hash order. Open each region just once per pass, including
    // missing ones (a single chunk write also generates probes for entity and POI files).
    static void readGrouped(Map<UUID,Path> worlds, Collection<Slot> slots, SlotReader reader) throws IOException {
        var byFile = new LinkedHashMap<Path,List<Slot>>();
        for (Slot slot : slots) {
            Path root = worlds.get(slot.world());
            if (root == null) throw new IOException("Unknown recovery world " + slot.world());
            byFile.computeIfAbsent(slot.file(root), ignored -> new ArrayList<>()).add(slot);
        }
        for (var group : byFile.entrySet()) {
            Path path = group.getKey();
            FileChannel channel;
            try {
                channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException absent) {
                for (Slot slot : group.getValue()) reader.accept(slot,null);
                continue;
            }
            try (channel) {
                for (Slot slot : group.getValue()) reader.accept(slot,slot.read(channel,path));
            }
        }
    }

    private static final class Batch {
        private final RecoveryStore store;
        private final Map<String,byte[]> items = new LinkedHashMap<>();
        private int bytes;

        Batch(RecoveryStore store) { this.store = store; }

        void add(String key, byte[] data) throws IOException {
            items.put(key,data);
            bytes += data.length;
            if (items.size() >= 128 || bytes >= (8 << 20)) flush();
        }

        void flush() throws IOException {
            store.stageChunks(items);
            items.clear();
            bytes = 0;
        }
    }

    // Transfer the loaded chunks from the first tick into the private baseline. A failed
    // commit cannot expose any of these writes. Later chunk deltas are packed during commit.
    static void stageInitialChunks(Map<String,byte[]> changes, RecoveryStore store) throws IOException {
        Batch batch = new Batch(store);
        for (var it = changes.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (!entry.getKey().startsWith("chunks/") || entry.getValue().length > LIMIT) continue;
            batch.add(entry.getKey(),entry.getValue());
            it.remove();
        }
        batch.flush();
    }

    // Keep one read handle per region. Each slot still rechecks its offset after reading.
    static int baseline(Map<UUID,Path> worlds, RecoveryStore store, java.util.function.BooleanSupplier cancelled)
            throws IOException {
        var batch = new Batch(store);
        int count = 0;
        var slots = list(worlds,cancelled).iterator();
        Slot slot = slots.hasNext() ? slots.next() : null;
        while (slot != null && !cancelled.getAsBoolean()) {
            Path root = worlds.get(slot.world());
            Path path = slot.file(root);
            try (var in = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                do {
                    if (cancelled.getAsBoolean()) return count;
                    byte[] bytes = slot.read(in,path);
                    if (bytes != null) {
                        batch.add(slot.key(),bytes);
                        count++;
                    }
                    slot = slots.hasNext() ? slots.next() : null;
                } while (slot != null && path.equals(slot.file(worlds.get(slot.world()))));
            }
        }
        if (!cancelled.getAsBoolean()) batch.flush();
        return count;
    }

    static Set<Slot> list(Map<UUID,Path> worlds) throws IOException {
        return list(worlds, () -> false);
    }

    private static Set<Slot> list(Map<UUID,Path> worlds, java.util.function.BooleanSupplier cancelled) throws IOException {
        var result = new LinkedHashSet<Slot>();
        for (var world : worlds.entrySet()) for (String kind : KINDS) {
            var folder = world.getValue().resolve(kind);
            if (!Files.exists(folder)) continue;
            if (Files.isSymbolicLink(folder)) throw new IOException("Linked region folder " + folder);
            try (var files = Files.newDirectoryStream(folder, "*.mca")) {
                for (Path file : files) {
                    if (cancelled.getAsBoolean()) return Set.of();
                    var match = FILE.matcher(file.getFileName().toString());
                    if (!match.matches()) throw new IOException("Unrecognized region file " + file);
                    int x = Integer.parseInt(match.group(1)) << 5;
                    int z = Integer.parseInt(match.group(2)) << 5;
                    try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                        if (in.size() == 0) continue;
                        var offsets = take(in, 0, 4096);
                        for (int i = 0; i < 1024; i++) if (offsets.getInt() != 0)
                            result.add(new Slot(world.getKey(), kind, x + i % 32, z + i / 32));
                    }
                }
            }
        }
        return result;
    }

    private static ByteBuffer take(FileChannel file, long offset, int size) throws IOException {
        var bytes = ByteBuffer.allocate(size);
        while (bytes.hasRemaining()) if (file.read(bytes, offset + bytes.position()) <= 0) throw new EOFException();
        return bytes.flip();
    }
}
