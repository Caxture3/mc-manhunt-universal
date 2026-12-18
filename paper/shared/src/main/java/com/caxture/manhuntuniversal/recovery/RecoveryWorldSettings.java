package com.caxture.manhuntuniversal.recovery;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.*;
import java.lang.reflect.Method;
import java.util.*;
import java.util.stream.Stream;

import static com.caxture.manhuntuniversal.recovery.RecoveryWorldCodec.*;

/** Main-thread metadata for an existing world. Apply after unloading chunks, before scheduling their ticks. */
public final class RecoveryWorldSettings {
    private static final int FORMAT = 1;
    private static final String BORDER = "world.level.border.WorldBorder$Settings";
    private static final String SPAWN = "world.level.storage.LevelData$RespawnData";
    private static final String[] WEATHER = {"clearWeatherTime", "rainTime", "thunderTime"};
    private static final String[] INTENSITY = {"rainLevel", "oRainLevel", "thunderLevel", "oThunderLevel"};
    private final Object level, metadata, weather, rules, border, dragon;
    private final boolean modern;
    private final RecoveryWorldCodec codec;
    private final RecoveryWorldSavedData saved;

    private RecoveryWorldSettings(World world) throws ReflectiveOperationException {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("World recovery requires the main thread");
        level = call(world, "getHandle");
        metadata = get(level, "serverLevelData");
        modern = metadata.getClass().getSimpleName().equals("PaperLevelOverrides");
        weather = modern ? call(level, "getWeatherData") : metadata;
        rules = call(level, "getGameRules");
        border = call(level, "getWorldBorder");
        dragon = call(level, "getDragonFight");
        codec = new RecoveryWorldCodec(level);
        saved = new RecoveryWorldSavedData(level, metadata, modern, codec);
    }

    public static byte[] capture(World world) {
        try {
            var buffer = new ByteArrayOutputStream();
            new RecoveryWorldSettings(world).write(world, new DataOutputStream(buffer));
            if (buffer.size() > MAX_BYTES) throw new IOException("World settings exceed 64 MiB");
            return buffer.toByteArray();
        } catch (ReflectiveOperationException | IOException error) {
            throw new IllegalStateException("Cannot capture world settings for " + world.getName(), error);
        }
    }

    public static void validate(World world, byte[] data) { read(world, data, false); }

    public static void restore(World world, byte[] data) { read(world, data, true); }

    private static void read(World world, byte[] data, boolean apply) {
        try {
            if (data.length > MAX_BYTES) throw new IOException("World settings exceed 64 MiB");
            var in = new DataInputStream(new ByteArrayInputStream(data));
            var changes = new ArrayList<Change>();
            new RecoveryWorldSettings(world).decode(world, in, changes);
            if (in.available() != 0) throw new IOException("Unexpected trailing world settings");
            if (apply) for (Change change : changes) change.apply();
        } catch (ReflectiveOperationException | IOException error) {
            throw new IllegalStateException("Cannot " + (apply ? "restore" : "validate") + " world settings for " + world.getName(), error);
        }
    }

    @FunctionalInterface
    interface Change { void apply() throws ReflectiveOperationException; }

    private Object rulesCodec() throws ReflectiveOperationException {
        Object flags = call(level, "enabledFeatures");
        return rules.getClass().getMethod("codec", flags.getClass()).invoke(null, flags);
    }

    private void write(World world, DataOutputStream out) throws ReflectiveOperationException, IOException {
        out.writeInt(FORMAT);
        out.writeUTF(world.getUID().toString());
        out.writeLong(world.getSeed());
        out.writeBoolean(modern);
        out.writeLong((long) call(metadata, "getGameTime"));
        if (modern) codec.write(out, call(call(level, "clockManager"), "packState"));
        else out.writeLong((long) call(metadata, "getDayTime"));
        out.writeUTF(((Enum<?>) call(metadata, "getDifficulty")).name());
        out.writeBoolean((boolean) call(metadata, "isDifficultyLocked"));
        codec.write(out, call(metadata, "getRespawnData"));
        for (String name : WEATHER) out.writeInt((int) get(weather, name));
        out.writeBoolean((boolean) get(weather, "raining"));
        out.writeBoolean((boolean) get(weather, "thundering"));
        for (String name : INTENSITY) out.writeFloat(field(mc("world.level.Level"), name).getFloat(level));
        codec.write(out, mc(BORDER).getConstructor(border.getClass()).newInstance(border));
        codec.write(out, rulesCodec(), rules);
        out.writeBoolean(dragon != null);
        if (dragon != null) {
            // 1.21.11 saveData hardcodes isRespawning=false. Its live crystal references cannot survive unloading.
            if (!modern && get(dragon, "respawnStage") != null) {
                throw new IllegalStateException("Cannot snapshot a 1.21.11 dragon resurrection in progress");
            }
            codec.write(out, modern ? dragon : call(dragon, "saveData"));
        }
        saved.write(out);
    }

    private void decode(World world, DataInputStream in, List<Change> changes) throws ReflectiveOperationException, IOException {
        if (in.readInt() != FORMAT || !in.readUTF().equals(world.getUID().toString())
                || in.readLong() != world.getSeed() || in.readBoolean() != modern) {
            throw new IOException("Incompatible world or settings format");
        }
        long gameTime = in.readLong();
        // The border and scheduled functions depend on game time, which is independent from daylight.
        changes.add(() -> set(metadata, "setGameTime", long.class, gameTime));
        if (modern) {
            Object manager = call(level, "clockManager");
            Object packed = codec.read(in, "world.clock.PackedClockStates");
            Map<?, ?> states = (Map<?, ?>) call(packed, "clocks");
            Map<?, ?> clocks = (Map<?, ?>) get(manager, "clocks");
            if (!states.keySet().equals(clocks.keySet())) throw new IOException("World clock registry changed");
            changes.add(() -> {
                for (var entry : states.entrySet()) {
                    set(clocks.get(entry.getKey()), "loadFrom", entry.getValue().getClass(), entry.getValue());
                }
                call(manager, "setDirty");
            });
        } else {
            long dayTime = in.readLong();
            changes.add(() -> set(metadata, "setDayTime", long.class, dayTime));
        }
        Class<?> difficultyType = mc("world.Difficulty");
        Object difficulty = difficultyType.getMethod("valueOf", String.class).invoke(null, in.readUTF());
        boolean locked = in.readBoolean();
        Object spawn = codec.read(in, SPAWN);
        int[] durations = new int[WEATHER.length];
        for (int i = 0; i < durations.length; i++) durations[i] = in.readInt();
        boolean raining = in.readBoolean(), thundering = in.readBoolean();
        float[] intensity = new float[INTENSITY.length];
        for (int i = 0; i < intensity.length; i++) {
            intensity[i] = in.readFloat();
            if (!Float.isFinite(intensity[i])) throw new IOException("Invalid weather intensity");
        }
        Object settings = codec.read(in, BORDER);
        Object archivedRules = codec.read(in, rulesCodec());
        changes.add(() -> {
            set(metadata, "setDifficulty", difficultyType, difficulty);
            set(metadata, "setDifficultyLocked", boolean.class, locked);
            set(metadata, "setSpawn", mc(SPAWN), spawn);
            // Bypass weather command events and their randomized timer resets.
            for (int i = 0; i < durations.length; i++) put(weather, WEATHER[i], durations[i]);
            put(weather, "raining", raining);
            put(weather, "thundering", thundering);
            if (modern) call(weather, "setDirty");
            for (int i = 0; i < intensity.length; i++) field(mc("world.level.Level"), INTENSITY[i]).setFloat(level, intensity[i]);
            set(border, "applySettings", mc(BORDER), settings);
            call(border, "setDirty");
            applyRules(archivedRules);
        });
        if (in.readBoolean() != (dragon != null)) throw new IOException("Dragon fight availability changed");
        if (dragon != null) {
            Object state = codec.read(in, modern ? "world.level.dimension.end.EnderDragonFight"
                    : "world.level.dimension.end.EndDragonFight$Data");
            changes.add(() -> applyDragon(state));
        }
        saved.decode(in, changes);
    }

    private void applyRules(Object source) throws ReflectiveOperationException {
        Class<?> ruleType = mc("world.level.gamerules.GameRule");
        Method read = rules.getClass().getMethod("get", ruleType);
        Method write = rules.getClass().getMethod("set", ruleType, Object.class, mc("server.level.ServerLevel"));
        for (Object rule : ((Stream<?>) call(rules, "availableRules")).toList()) {
            Object value = read.invoke(source, rule);
            if (!Objects.equals(value, read.invoke(rules, rule))) write.invoke(rules, rule, value, level);
        }
    }

    /** Keep the live fight object, its level, event, arena origin and saved-data registration intact. */
    @SuppressWarnings("unchecked")
    private void applyDragon(Object source) throws ReflectiveOperationException {
        Object boss = get(dragon, "dragonEvent");
        call(boss, "removeAllPlayers");
        List<Integer> gateways = (List<Integer>) get(dragon, "gateways");
        gateways.clear();
        if (modern) {
            copy(dragon, source, "needsStateScanning", "dragonKilled", "hasPreviouslyKilledDragon", "dragonUUID",
                    "exitPortalLocation", "respawnStage", "respawnTime", "respawnCrystals");
            gateways.addAll((List<Integer>) get(source, "gateways"));
            call(dragon, "setDirty");
        } else {
            for (String flag : List.of("needsStateScanning", "dragonKilled", "previouslyKilled")) put(dragon, flag, call(source, flag));
            put(dragon, "dragonUUID", ((Optional<?>) call(source, "dragonUUID")).orElse(null));
            put(dragon, "portalLocation", ((Optional<?>) call(source, "exitPortalLocation")).orElse(null));
            gateways.addAll(((Optional<List<Integer>>) call(source, "gateways")).orElseThrow());
            put(dragon, "respawnStage", null);
            put(dragon, "respawnTime", 0);
            put(dragon, "respawnCrystals", null);
        }
        put(dragon, "ticksSinceDragonSeen", 0);
        put(dragon, "ticksSinceLastPlayerScan", 20);
        put(dragon, "ticksSinceCrystalsScanned", 100);
        put(dragon, modern ? "aliveCrystals" : "crystalsAlive", 0);
        set(boss, "setVisible", boolean.class, !(boolean) get(dragon, "dragonKilled"));
    }
}
