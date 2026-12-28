package com.caxture.manhuntuniversal.recovery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryPlayerFilesTest {
    @TempDir Path root;

    @Test
    void restoresOfflineFilesAndRemovesOnlyManagedNewcomerFiles() throws IOException {
        Path data = Files.createDirectory(root.resolve("data"));
        Path stats = Files.createDirectory(root.resolve("stats"));
        Path advancements = root.resolve("advancements");
        RecoveryPlayerFiles files = new RecoveryPlayerFiles(data, advancements, stats);
        UUID id = UUID.randomUUID();
        UUID later = UUID.randomUUID();
        Files.writeString(data.resolve(id + ".dat"), "initial");
        Files.writeString(data.resolve(id + ".dat_old"), "previous");
        Files.writeString(stats.resolve(id + ".json"), "{}");
        Map<String, byte[]> snapshot = new HashMap<>();
        files.readInto(snapshot);
        Files.writeString(data.resolve(id + ".dat"), "after");
        Files.delete(data.resolve(id + ".dat_old"));
        Files.writeString(data.resolve(later + ".dat"), "entered after snapshot");
        Files.writeString(stats.resolve(later + ".json"), "{}");
        Files.writeString(data.resolve("preserve.dat"), "unrelated");
        snapshot.put("worlds/other", new byte[0]);
        snapshot.put("players/advancements/" + id, new byte[]{1});
        files.replace(snapshot);
        assertEquals("initial", Files.readString(data.resolve(id + ".dat")));
        assertEquals("previous", Files.readString(data.resolve(id + ".dat_old")));
        assertEquals("{}", Files.readString(stats.resolve(id + ".json")));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(advancements.resolve(id + ".json")));
        assertFalse(Files.exists(data.resolve(later + ".dat")));
        assertFalse(Files.exists(stats.resolve(later + ".json")));
        assertEquals("unrelated", Files.readString(data.resolve("preserve.dat")));
    }

    @Test
    void unchangedOfflineFileIsNotReplacedButSameLengthEditsAreRolledBack() throws IOException {
        Path data = Files.createDirectory(root.resolve("data"));
        Path original = Files.write(data.resolve(UUID.randomUUID() + ".dat"),new byte[]{10,1});
        var stamp = Files.setLastModifiedTime(original,java.nio.file.attribute.FileTime.fromMillis(1234567890000L));
        var before = Files.getLastModifiedTime(stamp);
        var files = new RecoveryPlayerFiles(data,root.resolve("advancements"),root.resolve("stats"));
        Map<String,byte[]> snapshot = new HashMap<>();
        files.readInto(snapshot);
        files.replace(snapshot);
        assertEquals(before,Files.getLastModifiedTime(original));
        Files.write(original,new byte[]{10,2});
        Files.setLastModifiedTime(original,before);
        files.replace(snapshot);
        assertArrayEquals(new byte[]{10,1},Files.readAllBytes(original));
    }

    @Test
    void malformedOrMissingBaselineCannotTouchExistingFiles() throws IOException {
        Path data = Files.createDirectory(root.resolve("data"));
        Path original = Files.writeString(data.resolve(UUID.randomUUID() + ".dat"), "original");
        RecoveryPlayerFiles files = new RecoveryPlayerFiles(data, root.resolve("advancements"), root.resolve("stats"));
        assertThrows(IllegalArgumentException.class, () -> files.replace(Map.of("other", new byte[]{1})));
        for (String key : new String[]{"players/data/../../other", "players/stats/1-2-3-4-5",
                "players/mystery/" + UUID.randomUUID(), "players/advancements/" + UUID.randomUUID() + ".json"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> files.replace(Map.of("players/layout", new byte[]{1}, key, new byte[]{1})));
        }
        assertEquals("original", Files.readString(original));
    }
}
