package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.recovery.store.RecoveryStore;
import org.bukkit.*;
import org.bukkit.entity.Player;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static com.caxture.manhuntuniversal.recovery.RegionIndex.Slot;

/** World identity and native chunk adapter. Never replace an open region file. */
final class RecoveryWorlds {
    private final NativeChunks chunks;
    private final Map<UUID,World> worlds = new LinkedHashMap<>();
    private final Map<UUID,Object> levels = new HashMap<>();
    private final Map<UUID,Path> folders = new HashMap<>();
    private final byte[] version;
    private World buffer;
    // Worker-owned conservative union. In-memory snapshots can differ from disk even when
    // no save was requested after the capture. Keep those slots across all retained points.
    private final Set<Slot> touched = new HashSet<>();
    private boolean overflow;
    private java.time.Instant firstCommit;

    void committed(java.time.Instant at) {
        if (firstCommit == null) firstCommit = at;
    }

    private void touch(Collection<Slot> changes) {
        if (overflow) return;
        touched.addAll(changes);
        if (touched.size() > 200_000) {
            touched.clear();
            overflow = true;
        }
    }

    private final Map<World,Set<Long>> forced = new HashMap<>();
    private static String forcedKey(UUID world) { return "tickets/" + world; }

    private static Set<Long> readForced(byte[] bytes) {
        if (bytes == null || bytes.length % Long.BYTES != 0 || bytes.length > 8 * 65536)
            throw new IllegalArgumentException("Invalid forced chunks");
        var buffer = java.nio.ByteBuffer.wrap(bytes);
        var keys = new HashSet<Long>();
        while (buffer.hasRemaining()) {
            long key = buffer.getLong();
            if (Math.abs((long)(int)key) > 1875000 || Math.abs(key >> 32) > 1875000 || !keys.add(key))
                throw new IllegalArgumentException("Invalid chunk ticket");
        }
        return keys;
    }

    RecoveryWorlds(NativeChunks chunks) {
        this.chunks = chunks;
        for (World world : Bukkit.getWorlds()) {
            var id = world.getUID();
            worlds.put(id,world);
            levels.put(id,chunks.handle(world));
            folders.put(id,RegionLayout.folder(world).toAbsolutePath().normalize());
        }
        version = (Bukkit.getVersion() + "/2").getBytes(StandardCharsets.UTF_8);
        if (worlds.isEmpty() || new HashSet<>(folders.values()).size() != worlds.size())
            throw new IllegalStateException("Unsupported world layout");
    }

    void check() {
        if (Bukkit.getWorlds().size() != worlds.size() + (buffer == null ? 0 : 1)
                || worlds.values().stream().anyMatch(world -> Bukkit.getWorld(world.getUID()) != world))
            throw new IllegalStateException("World set changed");
    }

    Map<String,byte[]> metadata() {
        check();
        Map<String,byte[]> data = new HashMap<>();
        data.put("server",version.clone());
        worlds.forEach((id,world) -> {
            data.put("world/" + id,RecoveryWorldSettings.capture(world));
            var keys = world.getForceLoadedChunks().stream().mapToLong(Chunk::getChunkKey).sorted().toArray();
            var buffer = java.nio.ByteBuffer.allocate(keys.length * Long.BYTES);
            for (long key : keys) buffer.putLong(key);
            data.put(forcedKey(id),buffer.array());
        });
        return data;
    }

    void validate(Map<String,byte[]> data) {
        check();
        if (!Arrays.equals(version,data.get("server"))
                || data.keySet().stream().filter(k -> k.startsWith("world/")).count() != worlds.size())
            throw new IllegalStateException("Incompatible Paper build or world list");
        worlds.forEach((id,world) -> {
            RecoveryWorldSettings.validate(world,Objects.requireNonNull(data.get("world/" + id)));
            readForced(data.get(forcedKey(id)));
            if (!world.getPluginChunkTickets().isEmpty()) throw new IllegalStateException("Plugin holds chunks in " + world.getName());
        });
    }

    int baseline(RecoveryStore store, java.util.function.BooleanSupplier cancelled) throws IOException {
        return RegionIndex.baseline(folders,store,cancelled);
    }

    NativeChunks.Changes capture(boolean initial) { return chunks.capture(levels,initial); }

    void encode(NativeChunks.Changes changes, Map<String,byte[]> data, Set<String> deleted) throws IOException {
        touch(changes.memory().keySet());
        touch(changes.disk());
        long size = 0;
        for (Slot slot : changes.disk()) {
            byte[] bytes = slot.read(folders.get(slot.world()));
            if (bytes == null) deleted.add(slot.key()); else data.put(slot.key(),bytes);
            if (bytes != null) size += bytes.length;
            if (size > (256L << 20)) throw new IOException("Recovery queue exceeded 256 MiB");
        }
        for (var entry : changes.memory().entrySet()) {
            String key = entry.getKey().key();
            byte[] bytes = chunks.serialize(entry.getValue());
            if (bytes == null) deleted.add(key); else data.put(key,bytes);
            if (bytes != null) size += bytes.length;
            if (size > (256L << 20)) throw new IOException("Recovery queue exceeded 256 MiB");
        }
    }

    void flush() {
        check();
        for (World world : worlds.values()) {
            world.save(true);
            chunks.flush(levels.get(world.getUID()));
        }
    }

    record SafetyStats(boolean incremental,int scanned,int reused) {}

    SafetyStats safety(RecoveryStore store, Map<String,byte[]> settings, RecoveryWorlds previous,
                       RecoveryStore.Point point) throws IOException {
        // Rotate atomically: any saves while we make the checkpoint or unload players
        // belong to the next comparison, including for a point loaded after restart.
        var writes = chunks.takeWrites(levels,true);
        if (previous == null || previous.firstCommit == null || point.at().isBefore(previous.firstCommit)
                || previous.overflow || !folders.equals(previous.folders)
                || levels.entrySet().stream().anyMatch(e -> previous.levels.get(e.getKey()) != e.getValue())) {
            writes = Optional.empty();
        }
        writes.ifPresent(set -> set.addAll(previous.touched));
        return safety(store,settings,folders,writes);
    }

    static SafetyStats safety(RecoveryStore store, Map<String,byte[]> settings, Map<UUID,Path> folders,
                              Optional<Set<Slot>> candidates) throws IOException {
        int[] stats = new int[2];
        store.incrementalSafety(settings,archive -> {
            for (Slot slot : RegionIndex.list(folders)) {
                String key = slot.key();
                if (candidates.isPresent() && !candidates.get().contains(slot) && archive.reuse(key)) {
                    stats[1]++;
                    continue;
                }
                byte[] data = slot.read(folders.get(slot.world()));
                if (data == null) throw new IOException("Chunk disappeared during safety capture: " + key);
                archive.capture(key,data);
                stats[0]++;
            }
        });
        return new SafetyStats(candidates.isPresent(),stats[0],stats[1]);
    }

    /** Isolate online connections in the same server while the original levels drain. */
    void drain(RecoveryPlayers players) {
        check();
        if (Bukkit.getServer().isTickingWorlds()) throw new IllegalStateException("Cannot unload inside a world tick");
        if (!Bukkit.getOnlinePlayers().isEmpty()) {
            if (buffer == null) {
                String name = "mhu_recovery_buffer";
                if (Bukkit.getWorld(name) != null) throw new IllegalStateException("Buffer name already in use");
                var terrain = new org.bukkit.generator.ChunkGenerator() {
                    @Override public Location getFixedSpawnLocation(World world, Random random) {
                        return new Location(world,0.5,100,0.5);
                    }
                };
                buffer = Objects.requireNonNull(new WorldCreator(name).generator(terrain).type(WorldType.FLAT)
                        .generatorSettings("{\"layers\":[{\"block\":\"minecraft:air\",\"height\":1}],\"biome\":\"minecraft:plains\"}")
                        .generateStructures(false).createWorld());
                buffer.setAutoSave(false);
            }
            for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
                players.clearMenu(player);
                player.closeInventory();
                if (player.isDead()) player.spigot().respawn();
                player.leaveVehicle();
                if (!player.teleport(new Location(buffer,0.5,100,0.5))) throw new IllegalStateException("Transfer cancelled");
            }
        }
        for (var world : worlds.values()) {
            if (!world.getPlayers().isEmpty()) throw new IllegalStateException("Player remained in world");
            for (var chunk : world.getForceLoadedChunks()) {
                forced.computeIfAbsent(world,k -> new HashSet<>()).add(chunk.getChunkKey());
                chunk.setForceLoaded(false);
            }
            chunks.unload(levels.get(world.getUID()));
        }
    }

    void writeChunks(Map<Slot,byte[]> delta) {
        check();
        for (var handle : levels.values()) chunks.assertUnloaded(handle);
        for (var entry : delta.entrySet()) {
            Slot slot = entry.getKey();
            chunks.replace(Objects.requireNonNull(levels.get(slot.world())),slot,entry.getValue());
        }
        for (Object handle : levels.values()) chunks.flush(handle);
    }

    /** A storage queue can finish even when its worker logged an I/O failure. Read back before reloading. */
    void verifyChunks(Map<Slot,byte[]> delta) throws IOException {
        for (var entry : delta.entrySet()) {
            Slot slot = entry.getKey();
            byte[] actual = slot.read(folders.get(slot.world()));
            byte[] expected = entry.getValue();
            // Compound key order may differ after native NBT serialization.
            if (!Arrays.equals(expected,actual) && !Objects.equals(chunks.decode(expected),chunks.decode(actual)))
                throw new IOException("Recovery write verification failed for " + slot.key());
        }
    }

    void restoreSettings(Map<String,byte[]> meta) {
        check();
        for (var handle : levels.values()) chunks.assertUnloaded(handle);
        for (World world : worlds.values()) {
            RecoveryWorldSettings.restore(world,meta.get("world/" + world.getUID()));
        }
        forced.clear();
        worlds.forEach((id,world) -> forced.put(world,readForced(meta.get(forcedKey(id)))));
        releaseTickets();
    }

    void releaseTickets() {
        forced.forEach((world,keys) -> keys.forEach(key -> world.setChunkForceLoaded(key.intValue(),(int)(key >> 32),true)));
        forced.clear();
    }

    void removeBuffer() {
        if (buffer != null && Bukkit.unloadWorld(buffer,false)) buffer = null;
    }

    Map<Slot,byte[]> difference(RecoveryStore store, boolean undo) throws IOException {
        var reader = store.reader(undo);
        var keys = reader.keys();
        var values = new HashMap<Slot,byte[]>();
        long bytes = 0;
        // Unload may generate more save requests. Compare these too, including post-restore
        // extension writes when undoing a failed attempt.
        var dirty = new HashSet<>(store.changedSinceSafety());
        var late = chunks.takeWrites(levels,false);
        if (!undo && late.isPresent()) {
            for (Slot slot : late.get()) {
                String key = slot.key();
                if (!dirty.contains(key) && !reader.matches(key,slot.read(folders.get(slot.world()))))
                    dirty.add(key);
            }
        } else {
            // Failed restores can include arbitrary extension writes. Always inspect the
            // entire disk on undo or when the write journal cannot prove coverage.
            var remaining = new HashSet<>(keys);
            for (Slot slot : RegionIndex.list(folders)) {
                String key = slot.key();
                remaining.remove(key);
                if (!dirty.contains(key) && !reader.matches(key,slot.read(folders.get(slot.world()))))
                    dirty.add(key);
            }
            dirty.addAll(remaining);
        }
        for (String key : dirty) {
            if (!key.startsWith("chunks/")) continue;
            Slot slot = Slot.parse(key);
            if (!folders.containsKey(slot.world())) throw new IOException("Unknown dimension");
            byte[] data = keys.contains(key) ? reader.load(key) : null;
            if (data != null) {
                chunks.decode(data);
                bytes += data.length;
                if (bytes > Math.min(512L << 20,Runtime.getRuntime().maxMemory()/4)) throw new IOException("Recovery delta too large");
            }
            values.put(slot,data);
        }
        if (!undo) {
            for (Path path : folders.values()) {
                if (java.nio.file.Files.getFileStore(path).getUsableSpace() < bytes + (64L << 20))
                    throw new IOException("Insufficient storage for recovery");
            }
        }
        return values;
    }
}
