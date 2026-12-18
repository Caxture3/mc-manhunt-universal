package com.caxture.manhuntuniversal.extension;

import com.caxture.manhuntuniversal.api.recovery.RecoverySnapshot;

import java.io.*;
import java.util.*;

/** One bounded section. Extension IDs and configuration keys are data, never paths. */
record RecoveryArchive(Map<String, RecoverySnapshot> snapshots, Map<String, Object> frozen) {
    private static final String KEY = "extensions/state.bin";
    private static final int FORMAT = 1;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ITEMS = 100_000;
    private static final int MAX_DEPTH = 32;

    /** Version zero denotes a stateless owner, whose dependency must still match. */
    record Dependency(String id, String plugin, String controls, int version) { }

    Map<String, byte[]> encode(UUID session, List<Dependency> dependencies) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);
        out.writeInt(FORMAT);
        out.writeUTF(session.toString());
        out.writeInt(dependencies.size());
        for (Dependency dependency : dependencies) {
            out.writeUTF(dependency.id());
            out.writeUTF(dependency.plugin());
            out.writeUTF(dependency.controls());
            out.writeInt(dependency.version());
            if (dependency.version() > 0) {
                byte[] payload = snapshots.get(dependency.id()).bytes();
                out.writeInt(payload.length);
                out.write(payload);
            }
            checkSize(out.size());
        }
        writeValue(out, frozen, 0);
        checkSize(out.size());
        return Map.of(KEY, buffer.toByteArray());
    }

    static RecoveryArchive decode(UUID session, List<Dependency> expected, Map<String, byte[]> sections) throws IOException {
        byte[] bytes = sections.get(KEY);
        if (bytes == null || sections.keySet().stream().anyMatch(key -> key.startsWith("extensions/") && !key.equals(KEY))) {
            throw new IOException("Missing or unknown extension section");
        }
        checkSize(bytes.length);
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != FORMAT || !in.readUTF().equals(session.toString())) {
            throw new IOException("Incompatible extension archive or session");
        }
        if (in.readInt() != expected.size()) throw new IOException("Active extension set changed");
        Map<String, RecoverySnapshot> snapshots = new HashMap<>();
        for (Dependency dependency : expected) {
            var saved = new Dependency(in.readUTF(), in.readUTF(), in.readUTF(), in.readInt());
            if (!saved.equals(dependency)) throw new IOException("Incompatible recovery dependency: " + dependency.id());
            if (saved.version() > 0) {
                int size = in.readInt();
                if (size < 0 || size > RecoverySnapshot.MAX_BYTES || size > in.available()) {
                    throw new IOException("Invalid extension payload length");
                }
                snapshots.put(saved.id(), new RecoverySnapshot(saved.id(), saved.version(), in.readNBytes(size)));
            }
        }
        if (in.readUnsignedByte() != 'm') throw new IOException("Missing frozen extension configuration");
        var frozen = readMap(in, 0);
        if (in.available() != 0) throw new IOException("Trailing extension data");
        return new RecoveryArchive(Map.copyOf(snapshots), frozen);
    }

    private static void checkSize(int size) throws IOException {
        if (size > MAX_BYTES) throw new IOException("Extension archive exceeds 8 MiB");
    }

    private static int count(int count) throws IOException {
        if (count < 0 || count > MAX_ITEMS) throw new IOException("Invalid configuration collection size");
        return count;
    }

    // Preserve the exact scalar types accepted by ConfigTypes.immutable, including custom validators.
    private static void writeValue(DataOutputStream out, Object value, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("Configuration nesting too deep");
        checkSize(out.size());
        switch (value) {
            case String v -> { out.writeByte('s'); out.writeUTF(v); }
            case Boolean v -> out.writeByte(v ? 't' : 'f');
            case Byte v -> { out.writeByte('b'); out.writeByte(v); }
            case Short v -> { out.writeByte('h'); out.writeShort(v); }
            case Integer v -> { out.writeByte('i'); out.writeInt(v); }
            case Long v -> { out.writeByte('l'); out.writeLong(v); }
            case Double v -> { out.writeByte('d'); out.writeDouble(v); }
            case List<?> values -> {
                out.writeByte('a');
                out.writeInt(count(values.size()));
                for (Object item : values) writeValue(out, item, depth + 1);
            }
            case Map<?, ?> values -> {
                out.writeByte('m');
                out.writeInt(count(values.size()));
                for (var entry : values.entrySet()) {
                    out.writeUTF((String) entry.getKey());
                    writeValue(out, entry.getValue(), depth + 1);
                }
            }
            default -> throw new IOException("Unsupported extension configuration type");
        }
    }

    private static Map<String, Object> readMap(DataInputStream in, int depth) throws IOException {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = count(in.readInt()); i > 0; i--) {
            if (values.put(in.readUTF(), readValue(in, depth + 1)) != null) {
                throw new IOException("Duplicate frozen configuration key");
            }
        }
        return Collections.unmodifiableMap(values);
    }

    private static Object readValue(DataInputStream in, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("Configuration nesting too deep");
        return switch (in.readUnsignedByte()) {
            case 's' -> in.readUTF();
            case 't' -> true;
            case 'f' -> false;
            case 'b' -> in.readByte();
            case 'h' -> in.readShort();
            case 'i' -> in.readInt();
            case 'l' -> in.readLong();
            case 'd' -> {
                double value = in.readDouble();
                if (!Double.isFinite(value)) throw new IOException("Invalid floating-point value");
                yield value;
            }
            case 'a' -> {
                List<Object> values = new ArrayList<>();
                for (int i = count(in.readInt()); i > 0; i--) values.add(readValue(in, depth + 1));
                yield List.copyOf(values);
            }
            case 'm' -> readMap(in, depth);
            default -> throw new IOException("Unknown frozen configuration type");
        };
    }
}
