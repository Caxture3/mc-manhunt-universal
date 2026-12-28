package com.caxture.manhuntuniversal.recovery.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryStoreTest {
    private static final Instant T = Instant.parse("2026-11-04T12:30:00.000000123Z");
    private final UUID match = UUID.randomUUID();
    @TempDir Path dir;

    private RecoveryStore open() { return new RecoveryStore(dir); }

    @Test void ordinaryTerrainDeltasReuseVerificationAndRemainReadableAfterRestart() throws Exception {
        var store = open();
        store.begin(match);
        Map<String,byte[]> changes = new LinkedHashMap<>();
        for (int i = 0; i < 65; i++) changes.put("chunks/" + i,new byte[]{10,(byte)i});
        store.commit(match,T,changes,Set.of());
        store.commit(match,T.plusSeconds(1),Map.of("chunks/0",new byte[]{10,90}),Set.of("chunks/64"));
        store.finish(match,T.plusSeconds(2));
        store.verify();
        assertTrue(store.verificationStats().contains("reusedVerified=64 "));
        var reopened = open();
        reopened.verify();
        assertEquals(64,reopened.keys().size());
        assertArrayEquals(new byte[]{10,90},reopened.load("chunks/0"));
        assertArrayEquals(new byte[]{10,63},reopened.load("chunks/63"));
        assertFalse(reopened.keys().contains("chunks/64"));
    }

    @Test void selectedChunksEnforceDeltaLimitBeforeDeliveryAndKeepTombstones() throws Exception {
        var store = open();
        store.resetStage();
        store.stageChunks(Map.of("chunks/a",new byte[]{10,1},"chunks/b",new byte[]{10,2}));
        store.beginPrepared(match);
        store.commit(match,T,Map.of("core",new byte[]{9},"chunks/c",new byte[]{10}),Set.of());
        store.finish(match,T.plusSeconds(1));
        var reader = store.verifiedReader();
        var dirty = Set.of("chunks/a","chunks/b","chunks/c","chunks/deleted","core");
        var actual = new LinkedHashMap<String,byte[]>();
        assertThrows(IOException.class, () -> reader.readChunks(dirty,4,actual::put));
        assertTrue(actual.isEmpty());
        assertEquals(5,reader.readChunks(dirty,5,actual::put));
        assertEquals(Set.of("chunks/a","chunks/b","chunks/c","chunks/deleted"),actual.keySet());
        assertNull(actual.get("chunks/deleted"));
        for (String key : Set.of("chunks/a","chunks/b","chunks/c")) assertArrayEquals(store.load(key),actual.get(key));
    }

    @Test void verifiedSlicesRequireIdenticalCompressedBytesAndExactExpectedRef() throws Exception {
        var objects = new RecoveryObjects(dir);
        var packed = objects.pack(Map.of("a", new byte[]{10,1}, "b", new byte[]{10,2}));
        var a = packed.get("a");
        var b = packed.get("b");
        assertEquals(2,objects.verifyAll(packed.values()).inflated());
        assertEquals(2,objects.verifyAll(packed.values()).reused());
        var forged = new RecoveryObjects.Ref(b.hash(), a.length(), a.slice());
        assertThrows(IOException.class, () -> objects.verifyAll(Set.of(forged)));
        Path file = dir.resolve("objects").resolve(a.fileName());
        var stamp = Files.getLastModifiedTime(file);
        byte[] bytes = Files.readAllBytes(file);
        bytes[a.slice().offset()] ^= 1;
        Files.write(file,bytes);
        Files.setLastModifiedTime(file,stamp);
        assertThrows(IOException.class, () -> objects.verifyAll(packed.values()));
        assertEquals(1,objects.verifyAll(Set.of(b)).reused());
        assertEquals(1,new RecoveryObjects(dir).verifyAll(Set.of(b)).inflated());
    }

    @Test void safetyChecksSharedBytesAgainAndDoesNotPinDamagedData() throws Exception {
        var store = open();
        store.resetStage();
        store.stageChunks(Map.of("a",new byte[]{10,1}));
        store.beginPrepared(match);
        store.commit(match,T,Map.of(),Set.of());
        store.finish(match,T.plusSeconds(1));
        store.verifiedReader();
        try (var packs = Files.newDirectoryStream(dir.resolve("objects"),"*.pack")) {
            var file = packs.iterator().next();
            var bytes = Files.readAllBytes(file);
            bytes[0] ^= 1;
            Files.write(file,bytes);
        }
        assertThrows(IOException.class, () -> store.incrementalSafety(Map.of(), safety -> assertTrue(safety.reuse("a"))));
        assertFalse(open().interrupted());
        assertThrows(IOException.class,store::verify);
    }

    @Test void packedBaselineSurvivesRestartDeltaSafetyAndGarbageCollection() throws Exception {
        var store = open();
        store.resetStage();
        byte[] a = {10,1}, b = {10,2};
        store.stageChunks(Map.of("a",a, "b",b, "alias",a));
        long bytes = store.bytes();
        store.stageChunks(Map.of("again",b));
        assertEquals(bytes,store.bytes());
        assertTrue(open().available().isEmpty());
        store.beginPrepared(match);
        store.commit(match,T,Map.of("updated",a),Set.of("alias"));
        store.commit(match,T.plusSeconds(1),Map.of("updated",b),Set.of("b"));
        open().finish(match,T.plusSeconds(2));
        store = open();
        store.verify();
        assertEquals(Set.of("a","again","updated"),store.keys());
        assertArrayEquals(a,store.load("a"));
        assertArrayEquals(b,store.load("updated"));
        // An independent writer can place identical bytes in loose objects.
        open().safety(Map.of("updated",b,"a",a));
        assertEquals(Set.of("again"),store.changedSinceSafety());
        store.clearSafety();
        assertEquals(open().bytes(),store.bytes());
        var pack = dir.resolve("objects").resolve(RecoveryIndex.decode(
                new RecoveryObjects(dir).read(RecoveryCatalog.read(dir.resolve("catalog"))
                        .history().getFirst().index())).get("a").fileName());
        assertTrue(pack.toString().endsWith(".pack"));
        assertFalse(Files.exists(object(a)));
        Files.write(pack,new byte[]{0});
        assertThrows(IOException.class,open()::verify);
        store.begin(UUID.randomUUID());
        assertFalse(Files.exists(pack));
    }

    @Test void cancelledBaselineNeverPublishesAndOldLooseIndexCanStillBeRead() throws Exception {
        var store = open();
        store.begin(match);
        store.commit(match,T,Map.of("old",new byte[]{10}),Set.of());
        var index = RecoveryCatalog.read(dir.resolve("catalog")).history().getFirst().index();
        assertEquals(0x4D485501,java.nio.ByteBuffer.wrap(new RecoveryObjects(dir).read(index)).getInt());
        store.resetStage();
        store.stageChunks(Map.of("chunk",new byte[]{10,2}));
        assertThrows(IOException.class,() -> store.stageChunks(Map.of("",new byte[0])));
        store.finish(match,T.plusSeconds(1));
        assertEquals(Set.of("old"),open().keys());
        open().verify();
        try (var files = Files.list(dir.resolve("objects"))) {
            assertTrue(files.noneMatch(path -> path.toString().endsWith(".pack")));
        }
    }

    @Test void interruptedIncrementalSafetyDoesNotPublishOrChangePinnedData() throws Exception {
        var store = open();
        store.begin(match);
        store.commit(match,T,Map.of("core",new byte[]{7}),Set.of());
        store.finish(match,T.plusSeconds(1));
        long before = store.bytes();
        assertThrows(IOException.class,() -> store.incrementalSafety(Map.of(),journal -> {
            for (int i = 0; i < 130; i++) journal.capture("chunks/" + i,new byte[]{10,(byte)i});
            throw new IOException("read failed");
        }));
        assertFalse(open().interrupted());
        assertEquals(before,open().bytes());
        assertArrayEquals(new byte[]{7},open().load("core"));
        open().verify();
    }

    @Test void deltaComparedWithSafetyIncludesBothDeletionDirectionsAndChangedContent() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("same", new byte[]{1}, "updated", new byte[]{2},
                "only-in-target", new byte[]{1}), Set.of());
        store.finish(match, T.plusSeconds(1));
        assertThrows(IOException.class, store::changedSinceSafety);
        store.safety(Map.of("same", new byte[]{1}, "updated", new byte[]{3}, "only-in-safety", new byte[]{1}));
        var changes = Set.of("updated", "only-in-target", "only-in-safety");
        assertEquals(changes, store.changedSinceSafety());
        assertEquals(changes, open().changedSinceSafety());
        assertArrayEquals(new byte[]{2}, store.load("updated"));
        assertArrayEquals(new byte[]{3}, store.loadSafety("updated"));
        store.clearSafety();
        assertThrows(IOException.class, store::changedSinceSafety);
        store.safety(store.load());
        assertTrue(store.changedSinceSafety().isEmpty());
    }

    @Test void damagedIndexesCannotBeUsedForComparisonEvenAfterPreflight() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("world", new byte[]{1}), Set.of());
        store.finish(match, T.plusSeconds(1));
        store.safety(Map.of("world", new byte[]{2}));
        store.verify();
        store.verifySafety();
        var catalog = RecoveryCatalog.read(dir.resolve("catalog"));
        for (var ref : Set.of(catalog.history().getFirst().index(), catalog.safety())) {
            var path = dir.resolve("objects").resolve(ref.hash() + ".z");
            byte[] saved = Files.readAllBytes(path);
            if (ref.equals(catalog.safety())) store.safetyKeys();
            else store.keys();
            Files.write(path, new byte[]{1});
            assertThrows(IOException.class, store::changedSinceSafety);
            assertTrue(open().interrupted());
            Files.write(path, saved);
        }
    }

    @Test void resetStageReplacesTheBaselineWithoutInvalidatingThePriorCompletePoint() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("old", new byte[]{1}), Set.of());
        store.stage(Map.of("abandoned", new byte[]{2}), Set.of());
        store.resetStage();
        store.stage(Map.of("new", new byte[]{3}), Set.of());
        store.commit(match, T.plusSeconds(2), Map.of("latest", new byte[]{4}), Set.of());
        var history = RecoveryCatalog.read(dir.resolve("catalog")).history();
        assertEquals(2, history.size());
        var entries = new RecoveryObjects(dir).read(history.getLast().index());
        assertEquals(Set.of("new", "latest"), RecoveryIndex.decode(entries).keySet());
        open().finish(match, T.plusSeconds(1));
        assertEquals(Set.of("old"), open().keys());
        assertArrayEquals(new byte[]{1}, open().load("old"));
        assertFalse(Files.exists(object((byte)2)));
    }

    @Test void usageRemainsAccurateAcrossIncrementalCapturesAndEvictions() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        int count = 16;
        Map<String, byte[]> baseline = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            baseline.put("chunks/" + match + "/region/" + i + "/0", new byte[]{10, (byte)i});
        }
        store.stage(baseline, Set.of());
        assertEquals(open().bytes(), store.bytes());
        for (int i = 0; i < 30; i++) {
            store.commit(match, T.plusSeconds(i), Map.of("player", new byte[]{(byte)i}), Set.of());
            assertEquals(open().bytes(), store.bytes());
            if (i == 6) assertTrue(Files.exists(object((byte)1)), "Reclamation is batched");
            if (i == 17) assertFalse(Files.exists(object((byte)1)), "The next sweep reclaims expired blobs");
        }
        store.finish(match, T.plusSeconds(30));
        assertEquals(open().bytes(), store.bytes());
        assertEquals(count + 1, store.keys().size());
        store.safety(Map.of("player", new byte[]{29}, "undo", new byte[]{30}));
        assertEquals(open().bytes(), store.bytes());
        store.clearSafety();
        assertEquals(open().bytes(), store.bytes());
    }

    private Path object(byte... data) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        return dir.resolve("objects").resolve(hash + ".z");
    }

    @Test void stagingIsPrivateUntilCommittedAndARejectedBatchLeavesEarlierBatchesIntact() throws Exception {
        RecoveryStore store = open();
        assertThrows(IOException.class, () -> store.stage(Map.of(), Set.of()));
        store.begin(match);
        store.stage(Map.of("region", new byte[]{1}, "deleted", new byte[]{2}), Set.of());
        store.stageSources(Map.of("players", () -> new ByteArrayInputStream(new byte[]{3})), Set.of("deleted"));
        assertTrue(RecoveryCatalog.read(dir.resolve("catalog")).history().isEmpty());
        assertTrue(open().available().isEmpty());
        assertThrows(IOException.class, () -> store.stageSources(Map.of("failed", () -> {
            throw new IOException("interrupted");
        }), Set.of("region")));
        store.commit(match, T, Map.of("runtime", new byte[]{4}), Set.of());
        store.stage(Map.of("later", new byte[]{5}), Set.of("region"));
        store.finish(match, T.plusSeconds(1));
        assertEquals(Set.of("region", "players", "runtime"), open().keys());
        assertArrayEquals(new byte[]{1}, open().load("region"));
        assertFalse(Files.exists(object((byte)5)));

        store.begin(match);
        store.stage(Map.of("old-match", new byte[]{6}), Set.of());
        UUID other = UUID.randomUUID();
        store.begin(other);
        store.commit(other, T, Map.of("new-match", new byte[]{7}), Set.of());
        store.finish(other, T.plusSeconds(1));
        assertEquals(Set.of("new-match"), store.keys());
    }

    @Test void fullIndexesSurviveRestartAndDoNotDependOnExpiredParents() throws Exception {
        RecoveryStore store = open();
        assertTrue(store.available().isEmpty());
        assertEquals(0, store.bytes());
        store.begin(match);
        byte[] a = {11};
        byte[] b = {12};
        store.commit(match, T, Map.of("世界", a, "also", a, "drop", b), Set.of());
        Path obj = object(a);
        var time = Files.getLastModifiedTime(obj);
        for (int i = 1; i <= 5; i++) {
            open().commit(match, T.plusSeconds(i), Map.of("also", a), Set.of("drop"));
        }
        assertEquals(time, Files.getLastModifiedTime(obj));
        assertFalse(Files.exists(object(b)));
        assertTrue(store.available().isEmpty());
        open().finish(match, T.plusSeconds(6));
        assertEquals(new RecoveryStore.Point(match, T.plusSeconds(5)), open().available().orElseThrow());
        assertEquals(Set.of("世界", "also"), open().keys());
        assertArrayEquals(a, open().load("世界"));
        assertArrayEquals(a, open().load().get("also"));
        assertThrows(IOException.class, () -> open().load("drop"));
        assertThrows(IOException.class, () -> store.commit(match, T.plusSeconds(7), Map.of(), Set.of()));
        long size = store.bytes();
        assertTrue(size > 0);
        store.begin(UUID.randomUUID());
        assertTrue(open().available().isEmpty());
        assertFalse(Files.exists(obj));
        assertTrue(open().bytes() < size);
    }

    @Test void pinUsesCaptureWindowNotRestartTimeAndRejectsOutOfOrderCommit() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("x", new byte[]{1}), Set.of());
        store.commit(match, T.plusSeconds(16), Map.of("x", new byte[]{2}), Set.of());
        assertThrows(IOException.class, () -> store.commit(match, T, Map.of(), Set.of()));
        assertThrows(IOException.class, () -> store.finish(UUID.randomUUID(), T.plusSeconds(17)));
        open().finish(match, T.plusSeconds(15));
        assertEquals(T, open().available().orElseThrow().at());
        store.begin(match);
        store.commit(match, T, Map.of("x", new byte[]{3}), Set.of());
        store.finish(match, T.plusSeconds(15).plusNanos(1));
        assertTrue(open().available().isEmpty());
        assertThrows(IOException.class, store::load);
    }

    @Test void interruptedInputCannotPublishPartialChangesOrEraseOldData() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("old", new byte[]{31}), Set.of());
        long bytes = store.bytes();
        RecoveryStore.Source broken = () -> new InputStream() {
            @Override public int read() throws IOException { throw new IOException("failed read"); }
        };
        Map<String, RecoveryStore.Source> partial = new LinkedHashMap<>();
        partial.put("first", () -> new ByteArrayInputStream(new byte[]{1}));
        partial.put("broken", broken);
        assertThrows(IOException.class, () -> store.commitSources(match, T.plusSeconds(1), partial, Set.of("old")));
        assertEquals(bytes, store.bytes());
        assertThrows(IOException.class, () -> store.commit(match, T.plusSeconds(1),
                Map.of("old", new byte[]{1}), Set.of("old")));
        assertThrows(IOException.class, () -> store.safetySources(Map.of("undo", broken)));
        assertFalse(open().interrupted());
        open().finish(match, T.plusSeconds(2));
        assertEquals(T, open().available().orElseThrow().at());
        assertArrayEquals(new byte[]{31}, open().load("old"));
    }

    @Test void corruptionFallsBackBeforePinButFailsClosedAfterPin() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        byte[] old = {40};
        byte[] recent = {41};
        store.commit(match, T, Map.of("a", old), Set.of());
        store.commit(match, T.plusSeconds(1), Map.of("a", recent), Set.of());
        Files.copy(object(old), object(recent), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        store.finish(match, T.plusSeconds(2));
        assertEquals(T, open().available().orElseThrow().at());
        assertArrayEquals(old, open().load("a"));
        Files.write(object(old), new byte[]{0}, java.nio.file.StandardOpenOption.APPEND);
        assertThrows(IOException.class, store::verify);
        assertThrows(IOException.class, store::load);
        Files.delete(object(old));
        assertThrows(IOException.class, () -> open().load("a"));
    }

    @Test void safetySurvivesRestartAndKeepsSharedObjectsUntilBothReferencesExpire() throws Exception {
        RecoveryStore store = open();
        byte[] shared = {50};
        byte[] undo = {51};
        store.begin(match);
        store.commit(match, T, Map.of("key", shared), Set.of());
        store.finish(match, T.plusSeconds(1));
        store.safety(Map.of("same", shared, "undo", undo));
        assertTrue(open().interrupted());
        assertThrows(IOException.class, () -> open().safety(Map.of()));
        assertThrows(IOException.class, () -> open().begin(UUID.randomUUID()));
        open().verifySafety();
        assertArrayEquals(undo, open().loadSafety().get("undo"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        open().copySafetyTo("same", out);
        assertArrayEquals(shared, out.toByteArray());
        open().clearSafety();
        assertFalse(open().interrupted());
        assertThrows(IOException.class, store::loadSafety);
        assertFalse(Files.exists(object(undo)));
        assertArrayEquals(shared, open().load("key"));
    }

    @Test void corruptOrUnknownCatalogIsNeverOverwritten() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("x", new byte[]{4}), Set.of());
        Path catalog = dir.resolve("catalog");
        byte[] data = Files.readAllBytes(catalog);
        data[0] ^= 1;
        Files.write(catalog, data);
        assertThrows(IOException.class, () -> open().begin(UUID.randomUUID()));
        assertThrows(IOException.class, () -> open().available());
        assertThrows(IOException.class, () -> open().interrupted());
        assertArrayEquals(data, Files.readAllBytes(catalog));
        int body = data.length - 32;
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(java.util.Arrays.copyOf(data, body));
        System.arraycopy(hash, 0, data, body, hash.length);
        Files.write(catalog, data);
        assertThrows(IOException.class, () -> open().begin(UUID.randomUUID()));
        assertArrayEquals(data, Files.readAllBytes(catalog));
        Files.delete(catalog);
        assertThrows(IOException.class, () -> open().begin(UUID.randomUUID()));
        assertTrue(Files.exists(object((byte)4)));
    }

    @Test void unreadableIndexPreventsPartialPinAndSafetyDamageKeepsTheTransactionOpen() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("a", new byte[]{5}), Set.of());
        RecoveryCatalog current = RecoveryCatalog.read(dir.resolve("catalog"));
        Path index = dir.resolve("objects").resolve(current.history().getFirst().index().hash() + ".z");
        Files.write(index, new byte[]{1});
        assertThrows(IOException.class, () -> store.finish(match, T.plusSeconds(1)));
        assertTrue(open().available().isEmpty());
        assertThrows(IOException.class, () -> store.commit(match, T.plusSeconds(2), Map.of(), Set.of()));
        assertTrue(Files.exists(object((byte)5)));

        store.begin(UUID.randomUUID());
        store.safety(Map.of("a", new byte[]{6}));
        Files.delete(object((byte)6));
        assertThrows(IOException.class, store::verifySafety);
        assertThrows(IOException.class, store::loadSafety);
        assertTrue(open().interrupted());
        assertThrows(IOException.class, () -> open().begin(UUID.randomUUID()));
    }

    @Test void garbageCollectionIsLimitedToOwnFilesAndDoesNotTraverseNestedDirectories() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        store.commit(match, T, Map.of("../unsafe-name", new byte[]{7}), Set.of());
        Path objects = dir.resolve("objects");
        Path unrelated = Files.writeString(objects.resolve("notes"), "user data");
        Path nested = Files.createDirectory(objects.resolve("other")).resolve("5".repeat(64) + ".z");
        Files.writeString(nested, "keep");
        Path abandoned = Files.writeString(objects.resolve("mhu-12345.tmp"), "partial");
        open().begin(UUID.randomUUID());
        assertFalse(Files.exists(abandoned));
        assertEquals("user data", Files.readString(unrelated));
        assertEquals("keep", Files.readString(nested));
        assertFalse(Files.exists(dir.resolve("unsafe-name")));
        assertEquals(Files.size(dir.resolve("catalog")), store.bytes());
    }

    @Test void boundedKeysAndLargeStreamRoundTripWithoutAllocatingWholeFile() throws Exception {
        RecoveryStore store = open();
        store.begin(match);
        assertThrows(IOException.class, () -> store.commit(match, T, Map.of("a".repeat(4097), new byte[0]), Set.of()));
        assertThrows(IOException.class, () -> store.commit(match, T, Map.of("\uD800", new byte[0]), Set.of()));
        int size = 128 * 1024 * 1024 + 100;
        RecoveryStore.Source large = () -> new InputStream() {
            int remaining = size;
            @Override public int read() { return remaining-- > 0 ? 0 : -1; }
            @Override public int read(byte[] b, int off, int len) {
                if (remaining <= 0) return -1;
                int n = Math.min(remaining, len);
                java.util.Arrays.fill(b, off, off + n, (byte) 0);
                remaining -= n;
                return n;
            }
        };
        store.commitSources(match, T, Map.of("region", large, "empty", () -> new ByteArrayInputStream(new byte[0])), Set.of());
        store.finish(match, T.plusSeconds(1));
        assertTrue(store.bytes() < size / 8);
        class Counter extends OutputStream {
            long count;
            @Override public void write(int b) { count++; }
            @Override public void write(byte[] b, int off, int len) { count += len; }
        }
        Counter counter = new Counter();
        open().copyTo("region", counter);
        assertEquals(size, counter.count);
        assertArrayEquals(new byte[0], open().load("empty"));
    }
}
