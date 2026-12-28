package com.caxture.manhuntuniversal.recovery;

import org.bukkit.World;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.locks.LockSupport;
import static com.caxture.manhuntuniversal.recovery.RegionIndex.Slot;

/** Bind Paper's Mojang-mapped chunk lifecycle once, before allowing any recording. */
final class NativeChunks {
    private static final String MOON = "ca.spottedleaf.moonrise.patches.chunk_system.";
    private final Class<?> level = type("net.minecraft.server.level.ServerLevel");
    private final Class<?> access = type("net.minecraft.world.level.chunk.ChunkAccess");
    private final Class<?> full = type("net.minecraft.world.level.chunk.LevelChunk");
    private final Class<?> tag = type("net.minecraft.nbt.CompoundTag");
    private final Class<?> io = type(MOON + "io.MoonriseRegionFileIO");
    private final Class<?> kind = type(io.getName() + "$RegionFileType");
    private final Class<?> manager = type(MOON + "scheduling.ChunkHolderManager");
    private final Class<?> holder = type(MOON + "scheduling.NewChunkHolder");
    private final Class<?> serial = type("net.minecraft.world.level.chunk.storage.SerializableChunkData");
    private final Class<?> nbt = type("net.minecraft.nbt.NbtIo");
    private final Method encode = method(nbt,"write",tag,DataOutput.class);
    private final Method decode = method(nbt,"read",DataInput.class);
    private final Method copy = method(serial,"copyOf",level,access);
    private final Method write = method(serial,"write");
    private final Method save = method(io,"scheduleSave",level,int.class,int.class,tag,kind);
    private final Method flush = method(io,"flush",level);
    private final Method sync = method(io,"flushRegionStorages",level);
    private final Method getHolders = method(manager,"getChunkHolders");
    private final Method getChunk = method(holder,"getCurrentChunk");
    private final Method entities = method(holder,"getEntityChunk");
    private final Method poi = method(holder,"getPoiChunk");
    private final Method saveEntities = method(entities.getReturnType(),"save");
    private final Method transientEntities = method(entities.getReturnType(),"isTransient");
    private final Method savePoi = method(poi.getReturnType(),"save");
    private final Method dirtyPoi = method(poi.getReturnType(),"isDirty");
    private final Method time = method(level,"getGameTime");
    private final Method blockTicks = method(full,"getBlockTicks");
    private final Method fluidTicks = method(full,"getFluidTicks");
    private final Method scheduled = method(type(MOON + "ticks.ChunkSystemLevelChunkTicks"),"moonrise$isDirty",long.class);
    private final Method unsaved = method(full,"isUnsaved");
    private final Field x = field(holder,"chunkX"), z = field(holder,"chunkZ");
    private final Map<String,Object> kinds = Map.of("region", constant(kind,"CHUNK_DATA"),
            "entities",constant(kind,"ENTITY_DATA"), "poi",constant(kind,"POI_DATA"));
    private final Method recording, drain, stable, watchWrites, takeWrites;


    NativeChunks(String game, String product) throws ReflectiveOperationException {
        var agent = Class.forName("com.caxture.manhuntuniversal.agent.RecoveryAgent",true,ClassLoader.getSystemClassLoader());
        var journal = Class.forName("com.caxture.manhuntuniversal.agent.Journal",true,null);
        if (!Boolean.TRUE.equals(agent.getMethod("compatible",String.class,String.class).invoke(null,game,product)))
            throw new IllegalStateException("Recovery agent mismatch or unbound hooks");
        recording = method(journal,"recording",boolean.class);
        watchWrites = method(journal,"watchWrites",boolean.class);
        takeWrites = method(journal,"takeWrites",Map.class,boolean.class);
        drain = method(journal,"drain",Collection.class,Map.class);
        stable = method(journal,"stable",long.class,Map.class);
    }

    void recording(boolean on) { invoke(recording,null,on); }

    void watchWrites(boolean retain) { invoke(watchWrites,null,retain); }

    // Empty optional means coverage was lost. An empty set means no writes were observed.
    Optional<Set<Slot>> takeWrites(Map<UUID,Object> levels, boolean again) {
        Map<Object,Set<Long>> writes = new IdentityHashMap<>();
        if (!(boolean)invoke(takeWrites,null,writes,again)) return Optional.empty();
        var slots = new HashSet<Slot>();
        levels.forEach((id,handle) -> {
            for (long pos : writes.getOrDefault(handle,Set.of())) {
                for (String kind : RegionIndex.KINDS) slots.add(new Slot(id,kind,(int)pos,(int)(pos >> 32)));
            }
        });
        return Optional.of(slots);
    }

    record Changes(Map<Slot,Object> memory, Set<Slot> disk, long lease, Map<Object,Set<Long>> watched) {}

    boolean stable(Changes changes) {
        return changes.disk().isEmpty() || (boolean)invoke(stable,null,changes.lease(),changes.watched());
    }
    Changes capture(Map<UUID,Object> levels, boolean initial) {
        Set<Object> dirty = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<Object,Set<Long>> saves = new IdentityHashMap<>();
        long lease = (long)invoke(drain,null,dirty,saves);
        var memory = new HashMap<Slot,Object>();
        var disk = new HashSet<Slot>();
        for (var entry : levels.entrySet()) {
            UUID world = entry.getKey();
            Object handle = entry.getValue();
            for (long pos : saves.getOrDefault(handle,Set.of())) {
                for (String k : RegionIndex.KINDS) disk.add(new Slot(world,k,(int)pos,(int)(pos >> 32)));
            }
            long gameTime = (long)invoke(time,handle);
            for (Object h : holders(manager(handle))) {
                int cx = (int)read(x,h), cz = (int)read(z,h);
                Object current = invoke(getChunk,h);
                var chunk = new Slot(world,"region",cx,cz);
                if (full.isInstance(current) && (dirty.contains(current) || disk.contains(chunk)
                        || initial && (boolean)invoke(unsaved,current)
                        // Tick queues store relative delays and may change without markUnsaved.
                        || (boolean)invoke(scheduled,invoke(blockTicks,current),gameTime)
                        || (boolean)invoke(scheduled,invoke(fluidTicks,current),gameTime))) {
                    // Paper also serializes this detached copy on its I/O workers.
                    memory.put(chunk,invoke(copy,null,handle,current));
                }
                Object slices = invoke(entities,h);
                if (slices != null && !(boolean)invoke(transientEntities,slices)) {
                    var key = new Slot(world,"entities",cx,cz);
                    Object value = invoke(saveEntities,slices);
                    memory.put(key,value);
                }
                Object points = invoke(poi,h);
                var key = new Slot(world,"poi",cx,cz);
                if (points != null && (initial || disk.contains(key) || (boolean)invoke(dirtyPoi,points)))
                    memory.put(key,invoke(savePoi,points));
            }
            if (!saves.getOrDefault(handle,Set.of()).isEmpty()) invoke(flush,null,handle);
        }
        disk.removeAll(memory.keySet());
        Map<Object,Set<Long>> watched = new IdentityHashMap<>();
        for (Slot slot : disk) {
            watched.computeIfAbsent(levels.get(slot.world()), k -> new HashSet<>())
                    .add(((long)slot.z() << 32) | (slot.x() & 0xffffffffL));
        }
        return new Changes(memory,disk,lease,watched);
    }

    byte[] serialize(Object detached) throws IOException {
        if (detached == null) return null;
        Object value = serial.isInstance(detached) ? invoke(write,detached) : detached;
        var stream = new ByteArrayOutputStream();
        invoke(encode,null,value,new DataOutputStream(stream));
        if (stream.size() > (32 << 20)) throw new IOException("Oversized chunk");
        return stream.toByteArray();
    }

    Object decode(byte[] bytes) {
        return bytes == null ? null : invoke(decode,null,new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    void replace(Object handle, Slot slot, byte[] bytes) {
        invoke(save,null,handle,slot.x(),slot.z(),decode(bytes),kinds.get(slot.kind()));
    }

    void flush(Object handle) { invoke(flush,null,handle); invoke(sync,null,handle); }
    Object handle(World world) { return call(world,"getHandle"); }
    private Object manager(Object handle) {
        Object scheduler = call(handle,"moonrise$getChunkTaskScheduler");
        return read(field(scheduler.getClass(),"chunkHolderManager"),scheduler);
    }
    private List<?> holders(Object manager) { return (List<?>)invoke(getHolders,manager); }

    /** No file is patched under a chunk holder. Detach players before draining transient tickets. */
    void assertUnloaded(Object handle) {
        if (!holders(manager(handle)).isEmpty()) throw new IllegalStateException("New chunk loaded during recovery");
    }

    void unload(Object handle) {
        Object source = call(handle,"getChunkSource");
        Object m = manager(handle);
        // A frozen dragon fight cannot release its central arena ticket after players leave.
        if (call(handle,"getDragonFight") != null) {
            Class<?> ticket = type("net.minecraft.server.level.TicketType");
            Class<?> pos = type("net.minecraft.world.level.ChunkPos");
            try {
                invoke(method(source.getClass(),"removeTicketWithRadius",ticket,pos,int.class),source,
                        constant(ticket,"DRAGON"),pos.getConstructor(int.class,int.class).newInstance(0,0),9);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot release dragon ticket",failure);
            }
        }
        long deadline = System.nanoTime() + 5_000_000_000L;
        int round = 0;
        while (!holders(m).isEmpty()) {

            if (System.nanoTime() > deadline) throw new IllegalStateException("Cannot drain " + holders(m).size()
                    + " holders, tickets=" + call(m,"getTicketsCopy"));
            call(m,"tick");
            call(m,"processTicketUpdates");
            call(m,"processUnloads");
            int tasks = 0;
            while (tasks < 128 && (boolean)call(source,"pollTask")) tasks++;
            // Paper expires transient tickets by manager ticks. Advance them in short bursts
            // without sleeping once per ticket tick. Back off if I/O or a persistent ticket stalls.
            round++;
            if (tasks == 0 && (round > 320 || round % 16 == 0)) LockSupport.parkNanos(1_000_000);
        }
        flush(handle);
    }

    static Class<?> type(String name) {
        try { return Class.forName(name); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name,e); }
    }
    private static Field field(Class<?> cls,String name) {
        try { return cls.getField(name); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name,e); }
    }
    private static Object read(Field field,Object target) {
        try { return field.get(target); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(field.toString(),e); }
    }
    private static Object constant(Class<?> cls,String name) { return read(field(cls,name),null); }
    private static Method method(Class<?> cls,String name,Class<?>... args) {
        try { return cls.getMethod(name,args); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name,e); }
    }
    private static Object call(Object target,String name) { return invoke(method(target.getClass(),name),target); }
    private static Object invoke(Method method,Object target,Object... args) {
        try { return method.invoke(target,args); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(method.toString(),e); }
    }
}
