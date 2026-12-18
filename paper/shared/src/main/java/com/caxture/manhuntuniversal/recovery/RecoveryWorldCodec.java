package com.caxture.manhuntuniversal.recovery;

import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Mojang-mapped runtime codec bridge. No object streams or filesystem access. */
final class RecoveryWorldCodec {
    static final int MAX_BYTES = 64 * 1024 * 1024;
    private final Object ops;
    private final Method encode, parse, result, writeTag, readTag, accounter;

    RecoveryWorldCodec(Object level) throws ReflectiveOperationException {
        Class<?> dynamicOps = Class.forName("com.mojang.serialization.DynamicOps");
        Object nbt = mc("nbt.NbtOps").getField("INSTANCE").get(null);
        ops = mc("core.HolderLookup$Provider").getMethod("createSerializationContext", dynamicOps)
                .invoke(call(level, "registryAccess"), nbt);
        Class<?> codec = Class.forName("com.mojang.serialization.Codec");
        encode = codec.getMethod("encodeStart", dynamicOps, Object.class);
        parse = codec.getMethod("parse", dynamicOps, Object.class);
        result = Class.forName("com.mojang.serialization.DataResult").getMethod("getOrThrow");
        Class<?> io = mc("nbt.NbtIo"), tracker = mc("nbt.NbtAccounter");
        writeTag = io.getMethod("writeAnyTag", mc("nbt.Tag"), DataOutput.class);
        readTag = io.getMethod("readAnyTag", DataInput.class, tracker);
        accounter = tracker.getMethod("create", long.class);
    }

    static Class<?> mc(String name) throws ClassNotFoundException {
        return Class.forName("net.minecraft." + name);
    }

    static Object call(Object target, String method) throws ReflectiveOperationException {
        return target.getClass().getMethod(method).invoke(target);
    }

    static void set(Object target, String method, Class<?> type, Object value) throws ReflectiveOperationException {
        target.getClass().getMethod(method, type).invoke(target, value);
    }

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static Object get(Object target, String name) throws ReflectiveOperationException {
        return field(target.getClass(), name).get(target);
    }

    static void put(Object target, String name, Object value) throws ReflectiveOperationException {
        field(target.getClass(), name).set(target, value);
    }

    static void copy(Object target, Object source, String... names) throws ReflectiveOperationException {
        for (String name : names) put(target, name, get(source, name));
    }

    static Object codec(String name) throws ReflectiveOperationException {
        return mc(name).getField("CODEC").get(null);
    }

    void write(DataOutputStream out, Object value) throws ReflectiveOperationException {
        write(out, value.getClass().getField("CODEC").get(null), value);
    }

    void write(DataOutputStream out, Object codec, Object value) throws ReflectiveOperationException {
        writeTag(out, result.invoke(encode.invoke(codec, ops, value)));
    }

    void writeTag(DataOutputStream out, Object tag) throws ReflectiveOperationException {
        writeTag.invoke(null, tag, out);
        if (out.size() > MAX_BYTES) throw new IllegalArgumentException("World settings exceed 64 MiB");
    }

    Object readTag(DataInputStream in) throws ReflectiveOperationException {
        return readTag.invoke(null, in, accounter.invoke(null, (long) MAX_BYTES));
    }

    Object read(DataInputStream in, String type) throws ReflectiveOperationException {
        return read(in, codec(type));
    }

    Object read(DataInputStream in, Object codec) throws ReflectiveOperationException {
        return result.invoke(parse.invoke(codec, ops, readTag(in)));
    }
}
