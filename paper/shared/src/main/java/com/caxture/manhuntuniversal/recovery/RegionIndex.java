package com.caxture.manhuntuniversal.recovery;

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
    }

    static Set<Slot> list(Map<UUID,Path> worlds) throws IOException {
        var result = new LinkedHashSet<Slot>();
        for (var world : worlds.entrySet()) for (String kind : KINDS) {
            var folder = world.getValue().resolve(kind);
            if (!Files.exists(folder)) continue;
            if (Files.isSymbolicLink(folder)) throw new IOException("Linked region folder " + folder);
            try (var files = Files.newDirectoryStream(folder, "*.mca")) {
                for (Path file : files) {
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
