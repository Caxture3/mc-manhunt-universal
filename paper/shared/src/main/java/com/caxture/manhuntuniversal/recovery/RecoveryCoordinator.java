package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.command.MhuCommand;
import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.extension.PaperExtensionService;
import com.caxture.manhuntuniversal.game.*;
import com.caxture.manhuntuniversal.i18n.LanguageService;
import com.caxture.manhuntuniversal.persistence.*;
import com.caxture.manhuntuniversal.presentation.MatchPresentation;
import com.caxture.manhuntuniversal.recovery.store.RecoveryStore;
import com.caxture.manhuntuniversal.runtime.ActiveGameCoordinator;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EnderDragon;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.logging.Level;

/** Serializes archive work on one worker, and all live world transitions on the primary thread. */
public final class RecoveryCoordinator implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final GameManager games;
    private final ConfigurationService config;
    private final PaperExtensionService api;
    private final RuntimePersistenceService runtime;
    private final RecoveryFreeze freeze;
    private final LanguageService language;
    private final Clock clock;
    private final RecoveryStore store;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .daemon(true).name("mhu-recovery").factory());
    private final ConcurrentLinkedQueue<Runnable> completed = new ConcurrentLinkedQueue<>();
    private NativeChunks chunks;
    private boolean attaching, attachFailed;
    private RecoveryPlayers players;
    private UUID match;
    private RecoveryWorlds recording, settled;
    private volatile long epoch;
    private boolean writing, initial, blocked;
    private boolean checking = true;
    private String phase = "preparing", detail = "";
    private Instant latest;
    private long bytes, skips, next;
    private Transaction tx;
    private RecoveryStore.Point pinned;

    public RecoveryCoordinator(JavaPlugin plugin, GameManager games, ActiveGameCoordinator active,
                               ConfigurationService config, PaperExtensionService api, RuntimePersistenceService runtime,
                               MatchPresentation presentation, LanguageService language, Clock clock) {
        this.plugin = plugin;
        this.games = games;
        this.config = config;
        this.api = api;
        this.runtime = runtime;
        this.freeze = new RecoveryFreeze(plugin,presentation);
        this.language = language;
        this.clock = clock;
        this.store = new RecoveryStore(plugin.getDataFolder().toPath().resolve("recovery"));
        active.onRecoveryBoundary(session -> started(session,true),this::ended);
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        plugin.getServer().getScheduler().runTaskTimer(plugin,this::tick,1,1);
        try {
            if (store.interrupted()) {
                checking = false;
                quarantine("Interrupted recovery. Safety checkpoint preserved.");
                return;
            }
        } catch (IOException error) {
            checking = false;
            recordingError(error);
            return;
        }
        async(() -> new Index(store.available().orElse(null),store.bytes(),store.interrupted()), index -> {
            checking = false;
            if (index.interrupted) { quarantine("Interrupted recovery. Safety checkpoint preserved."); return; }
            if (match != null) { configurationChanged(); return; }
            pinned = index.point;
            bytes = index.bytes;
            latest = pinned == null ? null : pinned.at();
            games.activeSession().filter(g -> g.state() == SessionState.RUNNING).ifPresent(session -> started(session,false));
            if (match == null) configurationChanged();
        }, error -> { checking = false; recordingError(error); });
    }

    private record Baseline(int slots,long bytes,long millis) {}
    private record Index(RecoveryStore.Point point,long bytes,boolean interrupted) {}

    public boolean quarantined() { return blocked; }

    private boolean enabled() { return config.get(BooleanConfigKey.ENABLE_RECOVER); }
    private void update(String state, String description) {
        phase = state;
        detail = description;
        api.recovery().statusUpdate(state.toUpperCase(Locale.ROOT),description,latest,bytes,skips);
    }
    private void notifyAdmins(String key, Map<String,String> values) {
        language.send(Bukkit.getConsoleSender(),key,values);
        for (var player : Bukkit.getOnlinePlayers()) {
            if (player.hasPermission(MhuCommand.ADMIN_PERMISSION)) language.send(player,key,values);
        }
    }

    private void quarantine(String reason) {
        blocked = true;
        api.recoveryBusy(true);
        runtime.recovering(true);
        if (!freeze.active()) freeze.begin();
        update("failed",reason);
        plugin.getLogger().severe(reason);
    }

    private boolean prepareAdapter() {
        if (chunks != null) return true;
        if (attaching) return false;
        var build = io.papermc.paper.ServerBuildInfo.buildInfo();
        if (build.buildNumber().orElse(-1) != RegionLayout.BUILD
                || !build.gitCommit().orElse("").startsWith(RegionLayout.COMMIT))
            throw new IllegalStateException("Recovery requires Paper " + Bukkit.getMinecraftVersion() + " #" + RegionLayout.BUILD);
        if (attachFailed) throw new IllegalStateException("Missing or incompatible Recovery Agent");
        if (!EmbeddedAgent.present()) {
            attaching = true;
            update("preparing",RecoveryProgress.ATTACHING);
            plugin.getLogger().info("Loading embedded Recovery Agent");
            async(() -> {
                EmbeddedAgent.attach();
                return true;
            }, ignored -> {
                attaching = false;
                configurationChanged();
            }, error -> {
                attaching = false;
                attachFailed = true;
                plugin.getLogger().log(Level.WARNING, "Cannot load embedded Recovery Agent. "
                        + "Restart with -javaagent:plugins/<ManhuntUniversal Paper jar> to enable recovery.", error);
                if (!enabled() && pinned == null) return;
                if (!phase.equals("finishing")) update("unavailable","Missing or incompatible Recovery Agent");
            });
            return false;
        }
        try {
            var adapter = new NativeChunks(Bukkit.getMinecraftVersion(),plugin.getPluginMeta().getVersion());
            players = new RecoveryPlayers();
            chunks = adapter;
            plugin.getLogger().info("Recovery Agent hooks verified");
            return true;
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IllegalStateException("Missing or incompatible Recovery Agent",failure);
        }
    }

    public void configurationChanged() {
        if (tx != null || blocked || checking || (phase.equals("finishing") && match == null)) return;
        if (!enabled() && pinned == null) {
            if (recording != null) stopRecording();
            update("disabled","");
            return;
        }
        try {
            if (!prepareAdapter()) return;
            if (recording == null && pinned == null) startRecording();
            else if (match == null && pinned != null) update("ready","");
        } catch (RuntimeException | LinkageError failure) {
            stopRecording();
            update("unavailable",message(failure));
            plugin.getLogger().log(Level.WARNING,"Recovery is unavailable",failure);
        }
    }

    private void started(GameSession session, boolean newMatch) {
        boolean warm = enabled() && recording != null && match == null;
        if (!warm) stopRecording();
        match = session.id();
        pinned = null;
        latest = null;
        skips = 0;
        UUID id = match;
        async(() -> {
            if (warm) store.beginPrepared(id);
            else store.begin(id);
            return store.bytes();
        }, size -> { if (id.equals(match)) bytes = size; },
                failure -> { if (id.equals(match)) recordingError(failure); });
        configurationChanged();
        if (phase.equals("standby")) update("preparing",RecoveryProgress.FIRST);
        else if (newMatch && enabled()) {
            notifyAdmins("recovery.start-warning",Map.of());
        }
    }

    private void startRecording() {
        long token = ++epoch;
        update("preparing",RecoveryProgress.BUILDING);
        RecoveryWorlds view = new RecoveryWorlds(chunks);
        recording = view;
        chunks.recording(true);
        writing = true;
        initial = true;
        next = 0;
        var source = players;
        long started = System.nanoTime();
        async(() -> {
            store.resetStage();
            if (token != epoch) return null;
            int slots = view.baseline(store,() -> token != epoch);
            if (token != epoch) return null;
            store.stage(source.offline(),Set.of());
            return new Baseline(slots,store.bytes(),TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        }, result -> {
            if (token != epoch || result == null) return;
            bytes = result.bytes();
            writing = false;
            next = 0;
            if (match == null) update("standby","");
            else update("preparing",RecoveryProgress.FIRST);
            notifyAdmins("recovery.baseline-ready",Map.of("ms",Long.toString(result.millis()),
                    "slots",Integer.toString(result.slots())));
        }, failure -> { if (token == epoch) recordingError(failure); });
        notifyAdmins("recovery.baseline-start",Map.of());
    }

    private void stopRecording() { stopRecording(false); }

    private void stopRecording(boolean retainWrites) {
        epoch++;
        settled = retainWrites ? recording : null;
        if (chunks != null) {
            if (settled != null) chunks.watchWrites(true);
            else chunks.recording(false);
            players.clearDeparted();
        }
        recording = null;
        writing = false;
    }

    private void ended(GameSession session) {
        if (!session.id().equals(match)) return;
        Instant cutoff = clock.instant();
        String cause = RecoveryProgress.atEnd(phase,detail,latest,cutoff,enabled());
        stopRecording(true);
        match = null;
        long token = epoch;
        update("finishing","");
        async(() -> {
            store.finish(session.id(),cutoff);
            return new Index(store.available().orElse(null),store.bytes(),false);
        }, index -> {
            if (token != epoch) return;
            pinned = index.point;
            bytes = index.bytes;
            latest = pinned == null ? null : pinned.at();
            if (pinned != null) update("ready","");
            else {
                stopRecording();
                String reason = attachFailed && enabled() ? "Missing or incompatible Recovery Agent" : cause;
                update(enabled() ? "unavailable" : "disabled",reason);
                if (enabled() || !reason.equals(RecoveryProgress.DISABLED))
                    plugin.getLogger().warning("Recovery point unavailable for " + session.id() + " - " + reason
                            + " (skipped=" + skips + ")");
            }
        }, failure -> { if (token == epoch) recordingError(failure); });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unloaded(org.bukkit.event.world.WorldUnloadEvent event) {
        // A lobby reload breaks journal continuity. Release the old level references,
        // retaining the pinned archive for a full disk comparison.
        if (settled != null && tx == null) {
            settled = null;
            chunks.recording(false);
        }
    }

    // A restored offline player may first log back in after another restart with recording disabled.
    @EventHandler(priority = EventPriority.LOWEST)
    public void joined(org.bukkit.event.player.PlayerJoinEvent event) {
        if (players != null || blocked || !RecoveryPlayerNative.hasMenu(event.getPlayer())) return;
        try {
            new RecoveryPlayerNative().restoreMenu(event.getPlayer());
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING,"Pending player items preserved until recovery adapter is available",error);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        if (recording != null) try { players.quit(event.getPlayer()); }
        catch (RuntimeException | LinkageError failure) { recordingError(failure); }
    }

    private void tick() {
        for (Runnable done; (done = completed.poll()) != null;) done.run();
        if (blocked || tx != null || recording == null || match == null || clock.millis() < next) return;
        if (writing) {
            if (next > 0) { skips++; next = clock.millis() + 5000; }
            return;
        }
        next = clock.millis() + 5000;
        try {
            var game = games.activeSession().orElseThrow();
            if (game.state() != SessionState.RUNNING || !game.id().equals(match)) return;
            if (game.targetEndWorldId().map(Bukkit::getWorld).map(world ->
                    world.getEntitiesByClass(EnderDragon.class).stream().noneMatch(d -> d.isValid() && d.getHealth() > 0))
                    .orElse(false)) { skips++; return; }
            if (!initial && Bukkit.getAverageTickTime() > 55) { skips++; return; }
            long started = System.nanoTime();
            RuntimeCheckpoint checkpoint = runtime.capture();
            var at = checkpoint.savedAt();
            var values = recording.metadata();
            values.putAll(players.capture(false));
            values.putAll(api.recovery().capture(match,at));
            var changes = recording.capture(initial);
            long token = epoch;
            UUID id = match;
            RecoveryWorlds view = recording;
            writing = true;
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started);
            long before = bytes;
            boolean first = latest == null;
            boolean completingBaseline = initial;
            async(() -> {
                var deleted = new HashSet<String>();
                values.put("core",RecoveryCheckpoint.encode(checkpoint));
                view.encode(changes,values,deleted);
                if (!chunks.stable(changes)) return -1L;
                if (completingBaseline) RegionIndex.stageInitialChunks(values,store);
                store.commit(id,at,values,deleted);
                view.committed(at);
                if (first) plugin.getLogger().info("First recovery snapshot committed for " + id + " at " + at
                        + " in " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started) + " ms");
                return store.bytes();
            }, size -> {
                if (token != epoch) return;
                if (size < 0) {
                    // The dirty journal was drained. Rebuild the baseline instead of losing these changes.
                    skips++;
                    startRecording();
                    return;
                }
                initial = false;
                latest = at;
                bytes = size;
                writing = false;
                update("recording","");
                if (first) notifyAdmins("recovery.first-ready",Map.of());
                plugin.getLogger().log(Boolean.getBoolean("mhu.recovery.metrics") ? Level.INFO : Level.FINE,
                        "Recovery capture ms=" + millis + " delta=" + (size-before)
                        + " dirty=" + changes.memory().size() + " skipped=" + skips);
            }, failure -> { if (token == epoch) recordingError(failure); });
        } catch (RuntimeException | LinkageError failure) { recordingError(failure); }
    }

    private void recordingError(Throwable failure) {
        stopRecording();
        update("failed",message(failure));
        plugin.getLogger().log(Level.SEVERE,"Recovery capture stopped. Last complete point preserved.",failure);
    }

    private String localized(CommandSender sender, String value) {
        return switch (value) {
            case RecoveryProgress.ATTACHING -> language.text(sender,"recovery.attaching");
            case RecoveryProgress.BUILDING -> language.text(sender,"recovery.building");
            case RecoveryProgress.FIRST -> language.text(sender,"recovery.first-pending");
            case RecoveryProgress.AGENT_PENDING -> language.text(sender,"recovery.agent-pending");
            case RecoveryProgress.INCOMPLETE -> language.text(sender,"recovery.baseline-incomplete");
            case RecoveryProgress.NO_FIRST -> language.text(sender,"recovery.no-first");
            case RecoveryProgress.DISABLED -> language.text(sender,"recovery.recording-off");
            case RecoveryProgress.EXPIRED -> language.text(sender,"recovery.expired");
            case RecoveryProgress.MISSING -> language.text(sender,"recovery.no-point");
            case "Missing or incompatible Recovery Agent", "Recovery agent mismatch or unbound hooks" ->
                    language.text(sender,"recovery.agent");
            case "Interrupted recovery. Safety checkpoint preserved." -> language.text(sender,"recovery.interrupted");
            case "Insufficient storage for recovery" -> language.text(sender,"recovery.storage");
            default -> value;
        };
    }

    public void describe(CommandSender sender) {
        language.send(sender,"recovery.status",Map.of("phase",language.text(sender,"recovery.phase." + phase),
                "detail",localized(sender,detail),"latest",latest == null ? "-" : latest.toString(),
                "bytes",Long.toString(bytes),"skips",Long.toString(skips)));
    }

    public void request(CommandSender sender,int seconds) {
        if (tx != null || blocked || checking || games.activeSession().isPresent() || seconds < 0 || seconds > 60) {
            language.send(sender,"command.busy");
            return;
        }
        if (pinned == null) {
            if (detail.isEmpty() && !phase.equals("finishing"))
                language.send(sender,"recovery.error",Map.of("reason",language.text(sender,"recovery.no-point")));
            describe(sender);
            return;
        }
        try {
            if (!prepareAdapter()) { describe(sender); return; }
            tx = new Transaction(sender,seconds,new RecoveryWorlds(chunks),pinned);
            api.recoveryBusy(true);
            update("restoring","");
            language.send(sender,"recovery.accepted");
            tx.run();
        } catch (RuntimeException | LinkageError failure) {
            if (tx != null) tx.failure(failure);
            else language.send(sender,"recovery.error",Map.of("reason",localized(sender,message(failure))));
        }
    }

    private final class Transaction {
        final CommandSender sender;
        final int seconds;
        final RecoveryWorlds view;
        final RecoveryStore.Point point;
        final UUID id = UUID.randomUUID();
        Map<String,byte[]> target, backup;
        RuntimeCheckpoint saved, lobby;
        boolean prepared, staged, safety, changed, appliedWorld, attemptedRestore;
        Throwable undoFailure;
        final long startedAt = System.nanoTime();
        long stageAt = startedAt;

        void timing(String stage) {
            long now = System.nanoTime();
            plugin.getLogger().info("Recovery " + stage + " ms=" + TimeUnit.NANOSECONDS.toMillis(now-stageAt)
                    + " totalMs=" + TimeUnit.NANOSECONDS.toMillis(now-startedAt));
            stageAt = now;
        }

        Transaction(CommandSender sender, int seconds, RecoveryWorlds view, RecoveryStore.Point point) {
            this.sender = sender;
            this.seconds = seconds;
            this.view = view;
            this.point = point;
        }

        void run() {
            async(() -> {
                if (!point.equals(store.available().orElseThrow()) || store.interrupted())
                    throw new IOException("Unexpected recovery index");
                Map<String,byte[]> data = new HashMap<>();
                var reader = store.verifiedReader();
                for (String key : reader.keys()) {
                    if (key.startsWith("chunks/")) RegionIndex.Slot.parse(key);
                    else data.put(key,reader.load(key));
                }
                return data;
            },this::prepare,this::failure);
        }

        void prepare(Map<String,byte[]> data) throws Exception {
            if (games.activeSession().isPresent()) throw new IllegalStateException("Match active");
            timing("preflight " + store.verificationStats());
            target = data;
            saved = RecoveryCheckpoint.read(target.get("core"),point.match(),point.at());
            view.validate(target);
            players.validate(target);
            prepared = true;
            api.recovery().prepare(point.match(),id,point.at(),target,seconds);
            runtime.recovering(true);
            freeze.begin();
            lobby = runtime.capture();
            backup = view.metadata();
            backup.putAll(players.capture(true));
            backup.put("core",RecoveryCheckpoint.encode(lobby));
            view.flush();
            timing("freeze and flush");
            RecoveryWorlds previous = settled;
            settled = null;
            async(() -> view.safety(store,backup,previous,point), stats -> {
                safety = true;
                timing("safety incremental=" + stats.incremental() + " read=" + stats.scanned() + " reused=" + stats.reused()
                        + " " + store.verificationStats());
                staged = true;
                runtime.stageRecovery(saved,id);
                changed = true;
                freeze.allow(() -> view.drain(players));
                freeze.reanchor();
                timing("drain");
                async(() -> view.difference(store,false), this::apply,this::failure);
            },this::failure);
        }

        void apply(Map<RegionIndex.Slot,byte[]> changes) {
            timing("difference changed=" + changes.size());
            appliedWorld = true;
            writeAndVerify(changes,target,this::restoreMatch,this::failure);
        }

        void writeAndVerify(Map<RegionIndex.Slot,byte[]> changes, Map<String,byte[]> snapshot,
                            Runnable done, Consumer<Throwable> failed) {
            freeze.allow(() -> view.writeChunks(changes));
            async(() -> {
                view.verifyChunks(changes);
                return true;
            }, ignored -> {
                freeze.allow(() -> {
                    view.restoreSettings(snapshot);
                    players.restore(snapshot);
                    view.removeBuffer();
                });
                freeze.reanchor();
                done.run();
            },failed);
        }

        void restoreMatch() {
            timing("write, verify and restore players");
            runtime.installRecoveryModel(saved,id);
            attemptedRestore = true;
            api.recovery().restore();
            api.recovery().restored();
            timing("restored before countdown");
            update("frozen","");
            freeze.countdown(games.activeSession().orElseThrow(),seconds,this::resume);
        }

        void resume() {
            try {
                runtime.resumeRecovery(saved,id);
                api.recovery().validateResume();
                freeze.release();
                api.recovery().resumed();
                runtime.recovering(false);
                api.recoveryBusy(false);
            } catch (Exception | LinkageError error) {
                failure(error);
                return;
            }
            tx = null;
            async(() -> { store.clearSafety(); return true; }, ok -> {}, error -> quarantine(message(error)));
            started(games.activeSession().orElseThrow(),false);
            language.send(sender,"recovery.resumed");
        }

        void failure(Throwable error) {
            plugin.getLogger().log(Level.SEVERE,"Recovery did not complete",error);
            try {
                if (changed && !freeze.active()) freeze.begin();
                if (attemptedRestore) {
                    try { api.recovery().undo(); }
                    catch (RuntimeException | LinkageError undo) { undoFailure = undo; }
                }
                if (staged) runtime.rollbackRecovery(id,lobby);
                if (!changed) { finishFailure(error); return; }
                if (!appliedWorld) {
                    freeze.allow(() -> {
                        view.releaseTickets();
                        players.restore(backup);
                        view.removeBuffer();
                    });
                    freeze.reanchor();
                    finishFailure(error);
                    return;
                }
                freeze.allow(() -> view.drain(players));
                freeze.reanchor();
                async(() -> {
                    store.verifySafety();
                    return view.difference(store,true);
                }, changes -> writeAndVerify(changes,backup,() -> finishFailure(error),this::fatal),this::fatal);
            } catch (Exception | LinkageError rollback) { fatal(rollback); }
        }

        void finishFailure(Throwable cause) {
            if (undoFailure != null) {
                undoFailure.addSuppressed(cause);
                fatal(undoFailure);
                return;
            }
            if (safety) async(() -> { store.clearSafety(); return true; }, ignored -> releaseFailure(cause),this::fatal);
            else releaseFailure(cause);
        }

        void releaseFailure(Throwable cause) {
            stopRecording();
            if (prepared) api.recovery().failed(message(cause),true);
            freeze.release();
            runtime.recovering(false);
            api.recoveryBusy(false);
            tx = null;
            update("ready",message(cause));
            language.send(sender,"recovery.error",Map.of("reason",localized(sender,message(cause))));
        }

        void fatal(Throwable error) {
            quarantine("Recovery rollback failed: " + message(error));
            plugin.getLogger().log(Level.SEVERE,detail,error);
            api.recovery().failed(detail,false);
            language.send(sender,"recovery.error",Map.of("reason",detail));
        }
    }

    private static String message(Throwable error) {
        return Objects.toString(error.getMessage(),error.getClass().getSimpleName());
    }

    @FunctionalInterface private interface Completion<T> { void run(T value) throws Exception; }
    private <T> void async(Callable<T> operation, Completion<T> done, Consumer<Throwable> failure) {
        worker.execute(() -> {
            try {
                T result = operation.call();
                completed.add(() -> {
                    try { done.run(result); }
                    catch (Exception | LinkageError error) { failure.accept(error); }
                });
            } catch (Exception | LinkageError error) { completed.add(() -> failure.accept(error)); }
        });
    }

    @Override public void close() {
        stopRecording();
        worker.shutdown();
        try {
            if (!worker.awaitTermination(15,TimeUnit.SECONDS)) worker.shutdownNow();
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        freeze.close();
    }
}
