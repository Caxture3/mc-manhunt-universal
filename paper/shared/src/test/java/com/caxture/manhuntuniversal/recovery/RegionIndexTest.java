package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.recovery.RegionIndex.Slot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class RegionIndexTest {
    private static final byte[] EMPTY_COMPOUND = {10, 0, 0, 0};
    private final UUID world = UUID.randomUUID();
    @TempDir Path root;

    @Test void keysUseCanonicalCoordinatesAndWorldIdentities() {
        for (String kind : List.of("region", "entities", "poi")) {
            var slot = new Slot(world, kind, -1875000, 1875000);
            assertEquals(slot, Slot.parse(slot.key()));
        }
        String prefix = "chunks/" + world + "/";
        for (String suffix : List.of("../0/0", "region/+2/0", "region/1/02", "region/-0/2",
                "region/0/-1875001", "entities/-2147483648/0", "poi/0/1875001",
                "region/1/2/", "region/3/4/5", "region/0", "region/0/abc")) {
            assertThrows(IllegalArgumentException.class, () -> Slot.parse(prefix + suffix), suffix);
        }
        assertThrows(IllegalArgumentException.class, () -> Slot.parse("chunks/invalid/region/1/2"));
    }

    @Test void readsAllSupportedCodecsAndKindsAcrossNegativeRegionBoundaries() throws Exception {
        var region = new Slot(world, "region", -33, -1);
        var entities = new Slot(world, "entities", 31, -32);
        var poi = new Slot(world, "poi", 32, 32);
        assertEquals(root.resolve("region/r.-2.-1.mca"), region.file(root));
        assertEquals(root.resolve("entities/r.0.-1.mca"), entities.file(root));
        assertEquals(root.resolve("poi/r.1.1.mca"), poi.file(root));
        write(region, 1, encode(1, EMPTY_COMPOUND));
        write(entities, 2, encode(2, EMPTY_COMPOUND));
        write(poi, 3, EMPTY_COMPOUND);
        Set<Slot> slots = RegionIndex.list(Map.of(world, root));
        assertEquals(Set.of(region, entities, poi), slots);
        var store = new com.caxture.manhuntuniversal.recovery.store.RecoveryStore(root.resolve("archive"));
        store.resetStage();
        assertEquals(0,RegionIndex.baseline(Map.of(world,root),store,() -> true));
        assertEquals(3,RegionIndex.baseline(Map.of(world,root),store,() -> false));
        store.beginPrepared(world);
        store.commit(world,java.time.Instant.EPOCH,Map.of(),Set.of());
        store.finish(world,java.time.Instant.EPOCH.plusSeconds(1));
        for (Slot slot : slots) assertArrayEquals(EMPTY_COMPOUND,store.load(slot.key()));
        for (Slot slot : slots) assertArrayEquals(EMPTY_COMPOUND, slot.read(root));
        assertNull(new Slot(world, "region", -34, -1).read(root));
    }

    @Test void firstTickReplacesBaselineChunksAndCommitsOtherDataTogether() throws Exception {
        var store = new com.caxture.manhuntuniversal.recovery.store.RecoveryStore(root.resolve("archive"));
        store.resetStage();
        store.stageChunks(Map.of("chunks/a",new byte[]{1},"chunks/b",new byte[]{2}));
        store.beginPrepared(world);
        var changes = new java.util.HashMap<>(Map.of("chunks/a",new byte[]{3},"core",new byte[]{4}));
        RegionIndex.stageInitialChunks(changes,store);
        assertEquals(Set.of("core"),changes.keySet());
        assertTrue(store.available().isEmpty());
        store.commit(world,java.time.Instant.EPOCH,changes,Set.of("chunks/b"));
        store.finish(world,java.time.Instant.EPOCH.plusSeconds(1));
        assertEquals(Set.of("chunks/a","core"),store.keys());
        assertArrayEquals(new byte[]{3},store.load("chunks/a"));
        assertArrayEquals(new byte[]{4},store.load("core"));
    }

    @Test void groupedReadsKeepSlotIdentityAcrossHolesDimensionsAndMissingFiles() throws Exception {
        var first = new Slot(world,"region",0,0);
        var other = new Slot(UUID.randomUUID(),"region",0,0);
        var hole = new Slot(world,"region",1,0);
        var missing = new Slot(world,"entities",0,0);
        write(first,2,encode(2,EMPTY_COMPOUND));
        var data = new java.util.HashMap<Slot,byte[]>();
        var slots = List.of(hole,missing,other,first);
        var worlds = Map.of(world,root,other.world(),root.resolve("other"));
        RegionIndex.readGrouped(worlds,slots,data::put);
        assertEquals(Set.copyOf(slots),data.keySet());
        assertArrayEquals(EMPTY_COMPOUND,data.get(first));
        for (var slot : List.of(hole,other,missing)) assertNull(data.get(slot));
        write(first,2,new byte[]{1,2});
        assertThrows(IOException.class, () -> RegionIndex.readGrouped(worlds,slots,data::put));
    }

    @Test void journalAndFullScanProduceIdenticalSafetyManifestsIncludingAddsAndDeletes() throws Exception {
        var unchanged = new Slot(world,"region",0,0);
        var edited = new Slot(world,"entities",0,0);
        var added = new Slot(world,"poi",0,0);
        var removed = new Slot(world,"region",32,0);
        write(unchanged,3,EMPTY_COMPOUND);
        write(edited,3,new byte[]{10,1,2});
        write(added,3,new byte[]{10,3,4});
        var archive = root.resolve("archive");
        var store = new com.caxture.manhuntuniversal.recovery.store.RecoveryStore(archive);
        store.resetStage();
        store.stageChunks(Map.of(unchanged.key(),EMPTY_COMPOUND,edited.key(),EMPTY_COMPOUND,removed.key(),EMPTY_COMPOUND));
        store.beginPrepared(world);
        store.commit(world,java.time.Instant.EPOCH,Map.of("core",new byte[]{1}),Set.of());
        store.finish(world,java.time.Instant.EPOCH.plusSeconds(1));
        var metadata = Map.of("core",new byte[]{2});
        var stats = RecoveryWorlds.safety(store,metadata,Map.of(world,root),java.util.Optional.of(Set.of(edited)));
        assertEquals(new RecoveryWorlds.SafetyStats(true,2,1),stats);
        var expected = store.loadSafety();
        assertEquals(Set.of("core",added.key(),edited.key(),removed.key()),store.changedSinceSafety());
        assertArrayEquals(new byte[]{10,1,2},expected.get(edited.key()));
        assertArrayEquals(EMPTY_COMPOUND,store.load(edited.key()));
        store.clearSafety();
        store = new com.caxture.manhuntuniversal.recovery.store.RecoveryStore(archive);
        assertEquals(new RecoveryWorlds.SafetyStats(false,3,0),
                RecoveryWorlds.safety(store,metadata,Map.of(world,root),java.util.Optional.empty()));
        store.verifySafety();
        assertEquals(expected.keySet(),store.safetyKeys());
        for (var item : expected.entrySet()) assertArrayEquals(item.getValue(),store.loadSafety(item.getKey()));
    }

    @Test void externalChunksResolveInTheirOwnWorldAndMissingFilesFailClosed() throws Exception {
        var slot = new Slot(world, "region", -1, 32);
        write(slot, 0x82, new byte[0]);
        assertThrows(IOException.class, () -> slot.read(root));
        Path external = root.resolve("region/c.-1.32.mcc");
        Files.write(external, encode(2, EMPTY_COMPOUND));
        UUID other = UUID.randomUUID();
        Path second = Files.createDirectory(root.resolve("second"));
        var otherSlot = new Slot(other, "region", -1, 32);
        assertNull(otherSlot.read(second));
        Files.createDirectories(second.resolve("region"));
        Files.copy(slot.file(root), otherSlot.file(second));
        assertEquals(Set.of(slot, otherSlot), RegionIndex.list(Map.of(world, root, other, second)));
        assertArrayEquals(EMPTY_COMPOUND, slot.read(root));
        assertThrows(IOException.class, () -> otherSlot.read(second));
    }

    @Test void missingOrBlankRegionsAreEmptyButPartialIndexesAndUnknownFilesFail() throws Exception {
        var slot = new Slot(world, "region", 0, 0);
        assertNull(slot.read(root));
        assertTrue(RegionIndex.list(Map.of(world, root)).isEmpty());
        Files.createDirectories(root.resolve("region"));
        Files.createFile(slot.file(root));
        assertNull(slot.read(root));
        assertTrue(RegionIndex.list(Map.of(world, root)).isEmpty());
        Files.write(slot.file(root), new byte[64]);
        assertThrows(IOException.class, () -> RegionIndex.list(Map.of(world, root)));
        Files.write(slot.file(root), new byte[8192]);
        Files.createFile(root.resolve("region/not-a-region.mca"));
        assertThrows(IOException.class, () -> RegionIndex.list(Map.of(world, root)));
    }

    @Test void rejectsUnsupportedCodecInvalidSectorAndDamagedPayloads() throws Exception {
        var slot = new Slot(world, "poi", 0, 0);
        write(slot, 99, EMPTY_COMPOUND);
        assertThrows(IOException.class, () -> slot.read(root));
        write(slot, 2, new byte[]{1, 2, 3});
        assertThrows(IOException.class, () -> slot.read(root));
        write(slot, 3, new byte[]{8, 0, 0});
        assertThrows(IOException.class, () -> slot.read(root));
        for (int offset : new int[]{1, 3}) {
            Files.write(slot.file(root), ByteBuffer.allocate(8192).putInt((offset << 8) | 1).array());
            assertThrows(IOException.class, () -> slot.read(root));
        }
        ByteBuffer oversized = ByteBuffer.allocate(12288).putInt((2 << 8) | 1);
        oversized.putInt(8192, (32 << 20) + 2);
        Files.write(slot.file(root), oversized.array());
        assertThrows(IOException.class, () -> slot.read(root));
    }

    private void write(Slot slot, int codec, byte[] bytes) throws IOException {
        var region = ByteBuffer.allocate(3 * 4096);
        int index = Math.floorMod(slot.z(), 32) * 32 + Math.floorMod(slot.x(), 32);
        region.putInt(index * 4, (2 << 8) | 1);
        region.position(8192).putInt(bytes.length + 1).put((byte)codec).put(bytes);
        Files.createDirectories(slot.file(root).getParent());
        Files.write(slot.file(root), region.array());
    }

    private static byte[] encode(int codec, byte[] data) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var stream = codec == 1 ? new GZIPOutputStream(bytes) : new DeflaterOutputStream(bytes)) {
            stream.write(data);
        }
        return bytes.toByteArray();
    }
}
