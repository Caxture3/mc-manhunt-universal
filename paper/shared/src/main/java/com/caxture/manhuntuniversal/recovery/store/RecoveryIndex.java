package com.caxture.manhuntuniversal.recovery.store;

import com.caxture.manhuntuniversal.recovery.store.RecoveryObjects.Ref;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

/** Canonical sorted full index. Deletions leave no reference or dependency on earlier commits. */
final class RecoveryIndex {
    private static final int FORMAT = 0x4D485501; // MHU, version 1
    static final int MAX_BYTES = 32 * 1024 * 1024;
    static final int MAX_KEYS = 200_000;
    private static final int MAX_KEY_BYTES = 4096;
    private static final long MAX_LOGICAL_BYTES = 1L << 40;

    private RecoveryIndex() {}

    static byte[] encodeKey(String key) throws IOException {
        if (key == null || key.isBlank() || key.length() > MAX_KEY_BYTES) throw new IOException("Invalid recovery key");
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_KEY_BYTES || !key.equals(new String(bytes, StandardCharsets.UTF_8))) {
            throw new IOException("Invalid recovery key encoding or length");
        }
        return bytes;
    }

    static byte[] encode(Map<String, Ref> entries) throws IOException {
        if (entries.size() > MAX_KEYS) throw new IOException("Too many recovery entries");
        var data = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(data)) {
            out.writeInt(FORMAT);
            out.writeInt(entries.size());
            long total = 0;
            for (var entry : entries.entrySet()) {
                byte[] key = encodeKey(entry.getKey());
                out.writeShort(key.length);
                out.write(key);
                entry.getValue().write(out);
                total += entry.getValue().length();
                if (data.size() > MAX_BYTES || total > MAX_LOGICAL_BYTES) throw new IOException("Recovery index too large");
            }
        }
        return data.toByteArray();
    }

    static Map<String, Ref> decode(byte[] data) throws IOException {
        var entries = new TreeMap<String, Ref>();
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (in.readInt() != FORMAT) throw new IOException("Unsupported recovery index");
            int count = in.readInt();
            if (count < 0 || count > MAX_KEYS) throw new IOException("Invalid recovery index count");
            long total = 0;
            for (int i = 0; i < count; i++) {
                int length = in.readUnsignedShort();
                if (length > MAX_KEY_BYTES) throw new IOException("Oversized recovery key");
                byte[] bytes = new byte[length];
                in.readFully(bytes);
                String key = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                if (key.isBlank() || (!entries.isEmpty() && entries.lastKey().compareTo(key) >= 0)) {
                    throw new IOException("Invalid or duplicate recovery key");
                }
                Ref ref = Ref.read(in, RecoveryObjects.MAX_BYTES);
                total += ref.length();
                if (total > MAX_LOGICAL_BYTES) throw new IOException("Recovery index too large");
                entries.put(key, ref);
            }
            if (in.read() != -1) throw new IOException("Trailing recovery index data");
        }
        return entries;
    }
}
