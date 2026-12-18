package com.caxture.manhuntuniversal.recovery;

import java.io.*;
import java.lang.reflect.Method;
import java.util.*;

import static com.caxture.manhuntuniversal.recovery.RecoveryWorldCodec.*;

/** Only already resident saved data is inspected. Server-wide data belongs to the primary world. */
final class RecoveryWorldSavedData {
    private static final String MAPS = "world.level.saveddata.maps.";
    private static final String SCOREBOARD = "world.scores.ScoreboardSaveData$Packed";
    private final Object level, raids, timers, storage;
    private final RecoveryWorldCodec codec;
    private final boolean modern;

    RecoveryWorldSavedData(Object level, Object metadata, boolean modern, RecoveryWorldCodec codec)
            throws ReflectiveOperationException {
        this.level = level;
        this.modern = modern;
        this.codec = codec;
        raids = call(level, "getRaids");
        timers = modern ? get(level, "scheduledEvents") : call(metadata, "getScheduledEvents");
        Object server = call(level, "getServer");
        storage = call(server, "overworld") == level ? call(modern ? server : level, "getDataStorage") : null;
    }

    void write(DataOutputStream out) throws ReflectiveOperationException, IOException {
        codec.write(out, raids);
        if (modern) codec.write(out, timers);
        else codec.writeTag(out, call(timers, "store"));
        out.writeBoolean(storage != null);
        if (storage == null) return;
        codec.write(out, scoreboardState(call(level, "getScoreboard")));
        Map<Integer, Object> maps = new TreeMap<>();
        Class<?> mapType = mc(MAPS + "MapItemSavedData");
        Object index = null;
        for (Object entry : ((Map<?, ?>) get(storage, "cache")).values()) {
            Object value = ((Optional<?>) entry).orElse(null);
            if (mapType.isInstance(value)) {
                int id = (int) call(get(value, "id"), "id");
                if (maps.put(id, value) != null) throw new IOException("Duplicate resident map " + id);
            } else if (value != null && value.getClass() == mc(MAPS + "MapIndex")) index = value;
        }
        out.writeBoolean(index != null);
        if (index != null) codec.write(out, index);
        out.writeInt(maps.size());
        for (var map : maps.entrySet()) {
            out.writeInt(map.getKey());
            codec.write(out, map.getValue());
        }
    }

    void decode(DataInputStream in, List<RecoveryWorldSettings.Change> changes) throws ReflectiveOperationException, IOException {
        Object savedRaids = codec.read(in, "world.entity.raid.Raids");
        Object savedTimers = modern ? codec.read(in, "world.level.timers.TimerQueue") : legacyTimers(in);
        changes.add(() -> {
            restoreRaids(savedRaids);
            restoreTimers(savedTimers);
        });
        if (in.readBoolean() != (storage != null)) throw new IOException("Primary world changed");
        if (storage == null) return;
        Object scoreboard = codec.read(in, SCOREBOARD);
        Object index = in.readBoolean() ? codec.read(in, MAPS + "MapIndex") : null;
        int count = in.readInt();
        if (count < 0 || count > MAX_BYTES / 16384) throw new IOException("Invalid map count");
        Map<Integer, Object> maps = new HashMap<>();
        for (int i = 0; i < count; i++) {
            int id = in.readInt();
            if (maps.put(id, codec.read(in, MAPS + "MapItemSavedData")) != null) throw new IOException("Duplicate map");
        }
        changes.add(() -> {
            restoreScoreboard(scoreboard);
            restoreMaps(maps, index);
        });
    }

    private Object legacyTimers(DataInputStream in) throws ReflectiveOperationException, IOException {
        Class<?> callbacks = mc("world.level.timers.TimerCallbacks");
        Object queue = timers.getClass().getConstructor(callbacks).newInstance(callbacks.getField("SERVER_CALLBACKS").get(null));
        Method load = timers.getClass().getDeclaredMethod("loadEvent", mc("nbt.CompoundTag"));
        load.setAccessible(true);
        List<?> tags = (List<?>) codec.readTag(in);
        for (Object tag : tags) load.invoke(queue, tag);
        if (((Queue<?>) get(queue, "queue")).size() != tags.size()) throw new IOException("Unrecognized scheduled function");
        return queue;
    }

    @SuppressWarnings("unchecked")
    private void restoreTimers(Object source) throws ReflectiveOperationException {
        Queue<Object> queue = (Queue<Object>) get(timers, "queue");
        queue.clear();
        queue.addAll((Queue<?>) get(source, "queue"));
        Class<?> table = Class.forName("com.google.common.collect.Table");
        Object events = get(timers, "events");
        table.getMethod("clear").invoke(events);
        table.getMethod("putAll", table).invoke(events, get(source, "events"));
        copy(timers, source, "sequentialId");
        if (modern) call(timers, "setDirty");
    }

    @SuppressWarnings("unchecked")
    private void restoreRaids(Object source) throws ReflectiveOperationException {
        Map<Object, Object> active = (Map<Object, Object>) get(raids, "raidMap");
        for (Object raid : active.values()) call(get(raid, "raidEvent"), "removeAllPlayers");
        active.clear();
        active.putAll((Map<?, ?>) get(source, "raidMap"));
        copy(raids, source, "nextId", "tick");
        call(raids, "setDirty");
    }

    private static Object scoreboardState(Object board) throws ReflectiveOperationException {
        Method store = mc("server.ServerScoreboard").getDeclaredMethod("store");
        store.setAccessible(true);
        return store.invoke(board);
    }

    private void restoreScoreboard(Object state) throws ReflectiveOperationException {
        Object board = call(level, "getScoreboard");
        if (state.equals(scoreboardState(board))) return;
        for (Object objective : List.copyOf((Collection<?>) call(board, "getObjectives"))) {
            set(board, "removeObjective", mc("world.scores.Objective"), objective);
        }
        for (Object team : List.copyOf((Collection<?>) call(board, "getPlayerTeams"))) {
            set(board, "removePlayerTeam", mc("world.scores.PlayerTeam"), team);
        }
        set(board, "load", mc(SCOREBOARD), state);
    }

    private void restoreMaps(Map<Integer, Object> maps, Object index) throws ReflectiveOperationException {
        Method replace = storage.getClass().getMethod("set", mc("world.level.saveddata.SavedDataType"),
                mc("world.level.saveddata.SavedData"));
        if (index != null) replace.invoke(storage, index.getClass().getField("TYPE").get(null), index);
        Class<?> idType = mc(MAPS + "MapId");
        Method type = mc(MAPS + "MapItemSavedData").getMethod("type", idType);
        for (var entry : maps.entrySet()) {
            Object id = idType.getConstructor(int.class).newInstance(entry.getKey());
            put(entry.getValue(), "id", id);
            replace.invoke(storage, type.invoke(null, id), entry.getValue());
        }
    }
}
