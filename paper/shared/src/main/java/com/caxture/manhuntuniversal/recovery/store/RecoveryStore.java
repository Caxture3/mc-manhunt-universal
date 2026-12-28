package com.caxture.manhuntuniversal.recovery.store;

import com.caxture.manhuntuniversal.recovery.store.RecoveryCatalog.Version;
import com.caxture.manhuntuniversal.recovery.store.RecoveryObjects.Ref;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Single-owner, serial I/O worker only. Construction performs no filesystem operations. */
public final class RecoveryStore {
    public record Point(UUID match, Instant at) {}

    @FunctionalInterface
    public interface Source {
        InputStream open() throws IOException;
    }

    private static final Duration WINDOW = Duration.ofSeconds(15);
    // At five-second intervals, sweep once a minute while the history is rolling.
    private static final int SWEEP_INTERVAL = 12;
    private static final long MAX_IN_MEMORY = 512L * 1024 * 1024;
    private static final System.Logger LOG = System.getLogger(RecoveryStore.class.getName());

    private final Path catalog;
    private final RecoveryObjects objects;
    private Ref cachedRef;
    private RecoveryObjects.Verification verification = new RecoveryObjects.Verification(0,0,0);
    private Map<String, Ref> cachedEntries;
    private Map<String, Ref> staged;
    private int evictionsUntilSweep;
    private RecoveryCatalog accountedCatalog;

    public RecoveryStore(Path dir) {
        catalog = dir.resolve("catalog");
        objects = new RecoveryObjects(dir);
    }

    public void begin(UUID match) throws IOException {
        writable();
        publishHistory(new RecoveryCatalog(Objects.requireNonNull(match), false, List.of(), null), true);
    }

    /** Start the formal match without discarding chunks prepared while the lobby was idle. */
    public void beginPrepared(UUID match) throws IOException {
        writable();
        if (staged == null) { begin(match); return; }
        publishCatalog(new RecoveryCatalog(Objects.requireNonNull(match), false, List.of(), null));
        cachedEntries = null;
        cachedRef = null;
        evictionsUntilSweep = 0;
    }

    /** Start a fresh baseline after a period with capture disabled, retaining prior eligible points. */
    public void resetStage() throws IOException {
        RecoveryCatalog current = writable();
        if (current.match() == null) publishCatalog(current);
        staged = new TreeMap<>();
    }

    /** Store baseline batches without exposing a partial recovery point. Commit consumes the staged changes. */
    public void stage(Map<String, byte[]> changes, Set<String> deletes) throws IOException {
        stage(changes, deletes, objects::put);
    }

    /** One bounded Anvil batch, published atomically before it can enter any snapshot. */
    public void stageChunks(Map<String,byte[]> batch) throws IOException {
        if (batch.isEmpty()) return;
        writable();
        if (staged == null || batch.size() > 128 || batch.values().stream().mapToLong(b -> b.length).sum() > (40L << 20))
            throw new IOException("Invalid recovery baseline batch");
        int count = staged.size();
        for (String key : batch.keySet()) {
            RecoveryIndex.encodeKey(key);
            if (!staged.containsKey(key)) count++;
        }
        if (count > RecoveryIndex.MAX_KEYS) throw new IOException("Too many recovery entries");
        staged.putAll(objects.pack(batch));
    }

    public void stageSources(Map<String, Source> changes, Set<String> deletes) throws IOException {
        stage(changes, deletes, objects::put);
    }

    private <T> void stage(Map<String, T> changes, Set<String> deletes, Writer<T> writer) throws IOException {
        RecoveryCatalog current = writable();
        if (staged == null && (current.finished() || current.match() == null)) throw new IOException("Inactive recovery session");
        if (staged == null) staged = base(current);
        merge(staged, changes, deletes, writer);
    }

    private Map<String, Ref> base(RecoveryCatalog current) throws IOException {
        return current.history().isEmpty() ? new TreeMap<>() : readIndex(current.history().getLast().index());
    }

    public void commit(UUID match, Instant at, Map<String, byte[]> changed, Set<String> deleted) throws IOException {
        append(match, at, changed, deleted, objects::put);
    }

    public void commitSources(UUID match, Instant at, Map<String, Source> changed, Set<String> deleted) throws IOException {
        append(match, at, changed, deleted, objects::put);
    }

    private <T> void append(UUID match, Instant at, Map<String, T> changed, Set<String> deleted,
                            Writer<T> writer) throws IOException {
        RecoveryCatalog current = active(match);
        var history = new ArrayList<>(current.history());
        if (!history.isEmpty() && at.isBefore(history.getLast().at())) throw new IOException("Stale recovery commit");
        Map<String, Ref> entries = staged == null ? base(current) : new TreeMap<>(staged);
        merge(entries, changed, deleted, writer);
        Ref index = objects.putIndex(RecoveryIndex.encode(entries));
        history.add(new Version(at, index));
        boolean evicted = history.size() > RecoveryCatalog.KEEP;
        if (evicted) history.removeFirst();
        boolean sweep = evicted && evictionsUntilSweep == 0;
        publishHistory(new RecoveryCatalog(match, false, history, null), sweep);
        if (evicted) evictionsUntilSweep = sweep ? SWEEP_INTERVAL - 1 : evictionsUntilSweep - 1;
    }

    @FunctionalInterface
    private interface Writer<T> {
        Ref write(T value) throws IOException;
    }

    private <T> void merge(Map<String, Ref> entries, Map<String, T> changed, Set<String> deleted,
                           Writer<T> writer) throws IOException {
        if (changed.size() > RecoveryIndex.MAX_KEYS || deleted.size() > RecoveryIndex.MAX_KEYS) {
            throw new IOException("Too many recovery changes");
        }
        int count = entries.size();
        for (String key : deleted) {
            RecoveryIndex.encodeKey(key);
            if (changed.containsKey(key)) throw new IOException("Conflicting recovery change and deletion");
            if (entries.containsKey(key)) count--;
        }
        for (String key : changed.keySet()) {
            RecoveryIndex.encodeKey(key);
            if (!entries.containsKey(key)) count++;
        }
        if (count > RecoveryIndex.MAX_KEYS) throw new IOException("Too many recovery entries");
        Map<String, Ref> additions = new HashMap<>();
        try {
            // A long match can generate more terrain than its starting baseline. Keep those
            // updates packable too, grouping nearby keys and bounding partially live packs.
            var chunks = new TreeMap<String,byte[]>();
            for (var entry : changed.entrySet()) {
                if (entry.getKey().startsWith("chunks/") && entry.getValue() instanceof byte[] data
                        && data.length <= (32 << 20)) chunks.put(entry.getKey(),data);
                else additions.put(entry.getKey(), writer.write(entry.getValue()));
            }
            if (!chunks.isEmpty()) writeChunkDelta(chunks,additions);
        } catch (IOException failure) {
            collect();
            throw failure;
        }
        deleted.forEach(entries::remove);
        entries.putAll(additions);
    }

    private void writeChunkDelta(Map<String,byte[]> chunks, Map<String,Ref> additions) throws IOException {
        var batch = new java.util.LinkedHashMap<String,byte[]>();
        long bytes = 0;
        for (var entry : chunks.entrySet()) {
            batch.put(entry.getKey(),entry.getValue());
            bytes += entry.getValue().length;
            if (batch.size() >= 32 || bytes >= (2 << 20)) {
                additions.putAll(objects.pack(batch));
                batch.clear();
                bytes = 0;
            }
        }
        if (!batch.isEmpty()) additions.putAll(objects.pack(batch));
    }

    /** Pin the latest complete capture strictly before the cutoff, including the 15 s lower bound. */
    public void finish(UUID match, Instant cutoff) throws IOException {
        RecoveryCatalog current = active(match);
        IOException failure = null;
        for (Version candidate : current.history().reversed()) {
            if (!candidate.at().isBefore(cutoff)) continue;
            if (Duration.between(candidate.at(), cutoff).compareTo(WINDOW) > 0) break;
            try {
                verify(candidate.index());
            } catch (IOException corrupt) {
                if (failure == null) failure = corrupt;
                else failure.addSuppressed(corrupt);
                continue;
            }
            if (failure != null) LOG.log(System.Logger.Level.WARNING, "Skipped damaged recovery point", failure);
            publishHistory(new RecoveryCatalog(match, true, List.of(candidate), null), true);
            return;
        }
        if (failure != null) throw failure;
        publishHistory(new RecoveryCatalog(match, true, List.of(), null), true);
    }

    /** Reads committed metadata only. Call verify() before applying a streamed restoration. */
    public Optional<Point> available() throws IOException {
        RecoveryCatalog current = RecoveryCatalog.read(catalog);
        if (!current.finished() || current.history().isEmpty()) return Optional.empty();
        return Optional.of(new Point(current.match(), current.history().getFirst().at()));
    }

    @FunctionalInterface
    public interface SelectedReader { void accept(String key, byte[] data) throws IOException; }

    /** One immutable manifest per transaction pass. Avoid reopening the catalog for every chunk. */
    public final class Reader {
        private final Map<String,Ref> entries;
        private Reader(Ref index) throws IOException { entries = readIndex(index); }
        public Set<String> keys() { return java.util.Collections.unmodifiableSet(entries.keySet()); }
        public byte[] load(String key) throws IOException {
            Ref ref = entries.get(key);
            if (ref == null) throw new IOException("Missing recovery entry " + key);
            return objects.read(ref);
        }
        /** A missing key in this manifest is a deletion. Bound the total before decoding any objects. */
        public long readChunks(Set<String> changes, long limit, SelectedReader consumer) throws IOException {
            var selected = new HashMap<String,Ref>();
            long bytes = 0;
            for (String key : changes) {
                if (!key.startsWith("chunks/")) continue;
                Ref ref = entries.get(key);
                if (ref != null) bytes += ref.length();
                if (bytes > limit) throw new IOException("Recovery delta too large");
                selected.put(key,ref);
            }
            objects.readSelected(selected,consumer);
            return bytes;
        }

        public boolean matches(String key, byte[] bytes) {
            Ref ref = entries.get(key);
            if (bytes == null) return ref == null;
            return ref != null && bytes.length == ref.length()
                    && ref.hash().equals(java.util.HexFormat.of().formatHex(RecoveryObjects.digest().digest(bytes)));
        }
    }

    public Reader reader(boolean safety) throws IOException { return new Reader(index(safety)); }

    /** Rebuild a full safety manifest from current keys. Missing keys are deletions.
     * Only changed payloads need new objects. Never publish a partial manifest. */
    public final class Safety {
        private final Reader target;
        private final Map<String,Ref> entries = new TreeMap<>();
        private final Map<String,byte[]> pending = new java.util.LinkedHashMap<>();
        private int bytes;
        private Safety(Reader target) { this.target = target; }

        public boolean reuse(String key) {
            Ref ref = target.entries.get(key);
            if (ref == null) return false;
            entries.put(key,ref);
            return true;
        }

        public void capture(String key, byte[] data) throws IOException {
            if (target.matches(key,data)) {
                reuse(key);
                return;
            }
            if (data.length > (32 << 20)) throw new IOException("Oversized safety chunk");
            pending.put(key,data);
            bytes += data.length;
            if (pending.size() >= 128 || bytes >= (8 << 20)) flush();
        }

        private void flush() throws IOException {
            if (pending.isEmpty()) return;
            entries.putAll(objects.pack(pending));
            pending.clear();
            bytes = 0;
        }
    }

    @FunctionalInterface
    public interface SafetyCapture { void run(Safety safety) throws IOException; }

    public void incrementalSafety(Map<String,byte[]> metadata, SafetyCapture capture) throws IOException {
        RecoveryCatalog current = writable();
        var safety = new Safety(reader(false));
        try {
            capture.run(safety);
            safety.flush();
            merge(safety.entries,metadata,Set.of(),objects::put);
            Ref index = objects.putIndex(RecoveryIndex.encode(safety.entries));
            verify(index);
            if (!current.equals(writable())) throw new IOException("Recovery point changed during safety capture");
            publishCatalog(current.withSafety(index));
        } catch (IOException | RuntimeException failure) {
            collect();
            throw failure;
        }
    }

    public void safety(Map<String, byte[]> full) throws IOException {
        checkpoint(full, objects::put);
    }

    public void safetySources(Map<String, Source> full) throws IOException {
        checkpoint(full, objects::put);
    }

    private <T> void checkpoint(Map<String, T> full, Writer<T> writer) throws IOException {
        RecoveryCatalog current = writable();
        if (current.match() == null) publishCatalog(current);
        Map<String, Ref> entries = new TreeMap<>();
        merge(entries, full, Set.of(), writer);
        Ref safety = objects.putIndex(RecoveryIndex.encode(entries));
        verify(safety);
        publishCatalog(current.withSafety(safety));
    }

    public boolean interrupted() throws IOException {
        return RecoveryCatalog.read(catalog).safety() != null;
    }

    public void clearSafety() throws IOException {
        RecoveryCatalog current = RecoveryCatalog.read(catalog);
        if (current.safety() != null) {
            publishCatalog(current.withSafety(null));
            cachedRef = null;
            cachedEntries = null;
            collect();
        }
    }

    public long bytes() throws IOException {
        if (!RecoveryObjects.present(catalog.getParent(), true)) return 0;
        // A store reopened by a later worker may have published a different history.
        RecoveryCatalog current = RecoveryCatalog.read(catalog);
        if (!current.equals(accountedCatalog)) {
            objects.scan(null);
            accountedCatalog = current;
        }
        return objects.bytes() + (RecoveryObjects.present(catalog, false) ? Files.size(catalog) : 0);
    }

    public String verificationStats() {
        return "inflated=" + verification.inflated() + " reusedVerified=" + verification.reused()
                + " packBytes=" + verification.compressedBytes();
    }

    public Reader verifiedReader() throws IOException {
        var reader = reader(false);
        verification = objects.verifyAll(reader.entries.values());
        return reader;
    }

    public void verify() throws IOException { verifiedReader(); }
    public void verifySafety() throws IOException { verify(index(true)); }

    public Map<String, byte[]> load() throws IOException { return all(index(false)); }
    public Map<String, byte[]> loadSafety() throws IOException { return all(index(true)); }

    /** Compare verified objects without materializing every chunk of both worlds. */
    public Set<String> changedSinceSafety() throws IOException {
        // Revalidate both manifests, even if a previous single-key read warmed the cache.
        var target = readIndex(index(false));
        var safety = readIndex(index(true));
        var keys = new HashSet<>(target.keySet());
        keys.addAll(safety.keySet());
        keys.removeIf(key -> target.containsKey(key) && target.get(key).sameContent(safety.get(key)));
        return Set.copyOf(keys);
    }

    public Set<String> keys() throws IOException { return Set.copyOf(entries(false).keySet()); }
    public Set<String> safetyKeys() throws IOException { return Set.copyOf(entries(true).keySet()); }

    public boolean sameObject(boolean safety, String key, byte[] bytes) throws IOException {
        Ref ref = entry(safety,key);
        return bytes != null && bytes.length == ref.length()
                && ref.hash().equals(java.util.HexFormat.of().formatHex(RecoveryObjects.digest().digest(bytes)));
    }

    public byte[] load(String key) throws IOException { return objects.read(entry(false, key)); }
    public byte[] loadSafety(String key) throws IOException { return objects.read(entry(true, key)); }

    public void copyTo(String key, OutputStream out) throws IOException { objects.copy(entry(false, key), out); }
    public void copySafetyTo(String key, OutputStream out) throws IOException { objects.copy(entry(true, key), out); }

    private RecoveryCatalog writable() throws IOException {
        RecoveryCatalog current = RecoveryCatalog.read(catalog);
        if (current.safety() != null) throw new IOException("Unresolved recovery transaction");
        return current;
    }

    private RecoveryCatalog active(UUID match) throws IOException {
        RecoveryCatalog current = writable();
        if (current.finished() || current.match() == null || !current.match().equals(match)) {
            throw new IOException("Inactive recovery session");
        }
        return current;
    }

    private Ref index(boolean safety) throws IOException {
        RecoveryCatalog current = RecoveryCatalog.read(catalog);
        if (safety && current.safety() != null) return current.safety();
        if (!safety && current.finished() && !current.history().isEmpty()) return current.history().getFirst().index();
        throw new IOException(safety ? "Missing safety checkpoint" : "No pinned recovery point");
    }

    private Map<String, Ref> readIndex(Ref ref) throws IOException {
        var entries = RecoveryIndex.decode(objects.read(ref));
        entries.values().forEach(objects::remember);
        return entries;
    }

    private Map<String, Ref> entries(boolean safety) throws IOException {
        Ref ref = index(safety);
        if (!ref.equals(cachedRef)) {
            cachedEntries = readIndex(ref);
            cachedRef = ref;
        }
        return cachedEntries;
    }

    private Ref entry(boolean safety, String key) throws IOException {
        Ref ref = entries(safety).get(key);
        if (ref == null) throw new IOException("Unknown recovery entry");
        return ref;
    }

    private void verify(Ref index) throws IOException {
        verification = objects.verifyAll(readIndex(index).values());
    }

    private Map<String, byte[]> all(Ref index) throws IOException {
        Map<String, Ref> entries = readIndex(index);
        if (entries.values().stream().mapToLong(Ref::length).sum() > MAX_IN_MEMORY) {
            throw new IOException("Recovery snapshot exceeds in-memory limit; use streaming reads");
        }
        Map<String, byte[]> result = new HashMap<>();
        for (var entry : entries.entrySet()) result.put(entry.getKey(), objects.read(entry.getValue()));
        return result;
    }

    private void publishCatalog(RecoveryCatalog next) throws IOException {
        next.publish(catalog);
        accountedCatalog = next;
    }

    private void publishHistory(RecoveryCatalog next, boolean collect) throws IOException {
        publishCatalog(next);
        if (next.history().isEmpty() || next.finished()) evictionsUntilSweep = 0;
        staged = null;
        cachedEntries = null;
        cachedRef = null;
        if (collect) collect();
    }

    private void collect() {
        // Never report a committed write as failed, or delete anything on an incomplete mark pass.
        try {
            RecoveryCatalog next = RecoveryCatalog.read(catalog);
            Set<String> keep = new HashSet<>();
            if (staged != null) for (Ref ref : staged.values()) keep.add(ref.fileName());
            Set<Ref> indexes = new HashSet<>();
            for (Version version : next.history()) indexes.add(version.index());
            if (next.safety() != null) indexes.add(next.safety());
            for (Ref index : indexes) {
                keep.add(index.hash() + ".z");
                for (Ref ref : readIndex(index).values()) keep.add(ref.fileName());
            }
            objects.scan(keep);
        } catch (IOException | RuntimeException error) {
            LOG.log(System.Logger.Level.WARNING, "Deferred recovery object cleanup", error);
        }
    }
}
