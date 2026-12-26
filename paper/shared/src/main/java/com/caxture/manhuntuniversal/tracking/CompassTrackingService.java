package com.caxture.manhuntuniversal.tracking;

import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.config.DecimalConfigKey;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.game.GameManager;
import com.caxture.manhuntuniversal.game.GameSession;
import com.caxture.manhuntuniversal.game.Role;
import com.caxture.manhuntuniversal.game.SessionState;
import com.caxture.manhuntuniversal.game.TrackingSettingsSnapshot;
import com.caxture.manhuntuniversal.i18n.LanguageService;
import com.caxture.manhuntuniversal.player.PendingPlayerState;
import com.caxture.manhuntuniversal.protocol.ProtocolNamespace;
import com.caxture.manhuntuniversal.protocol.TrackingAvailability;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.generator.structure.Structure;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import com.caxture.manhuntuniversal.api.locating.*;
import com.caxture.manhuntuniversal.api.WorldPosition;
import com.caxture.manhuntuniversal.api.tracking.LocateResult;
import java.util.function.BiConsumer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class CompassTrackingService implements ReadOnlyLocatingService.Backend {
    private static final int OFFHAND_SLOT = 40;
    private static final int PREFERRED_HOTBAR_SLOT = 8;
    private static final List<Structure> VILLAGES = List.of(
            Structure.VILLAGE_PLAINS,
            Structure.VILLAGE_DESERT,
            Structure.VILLAGE_SAVANNA,
            Structure.VILLAGE_SNOWY,
            Structure.VILLAGE_TAIGA);

    private final JavaPlugin plugin;
    private final Server server;
    private final GameManager gameManager;
    private final ConfigurationService configuration;
    private final LanguageService languages;
    private final TrackingSelectionPresenter selectionPresenter;
    private final PendingPlayerState pendingPlayers;
    private final Clock clock;
    private final org.bukkit.NamespacedKey markerKey;
    private final org.bukkit.NamespacedKey sessionKey;
    private final org.bukkit.NamespacedKey kindKey;
    private final TrackingSearchQueue searchQueue = new TrackingSearchQueue();
    private final SharedSearchCache<StructureSearchKey, PortalPoint> sharedStructures = new SharedSearchCache<>(
            512, 300_000_000_000L, 15_000_000_000L, System::nanoTime, searchQueue::invalidate);
    private final PortalSearchEngine portalEngine;
    private final StructureTargetIndex structureTargets = new StructureTargetIndex(512);
    private final NearbyStructureProbe nearbyStructures;
    private final TrackingTickSchedule tickSchedule = new TrackingTickSchedule();
    private final PortalInvalidationBuffer pendingPortalChanges = new PortalInvalidationBuffer();
    private long searchCycle;
    // Retained through finish/start for same-match role reassignment; holds no player/world objects.
    private final StructureUnlockAnnouncements unlockAnnouncements = new StructureUnlockAnnouncements();
    private final java.util.Set<UUID> coreUseDenied = new java.util.HashSet<>();
    private ExtendedTrackingController extensions;
    private java.util.function.Predicate<UUID> startupHeld=ignored->false;
    public void startupHeld(java.util.function.Predicate<UUID> predicate){startupHeld=Objects.requireNonNull(predicate);}
    private final DeferredTrackingRefresh deferredNativeRefresh=new DeferredTrackingRefresh();
    private final Set<UUID> forcedNativeRefresh=new HashSet<>();
    public com.caxture.manhuntuniversal.extension.tracking.TrackingRegistryService enableExtensions(
            com.caxture.manhuntuniversal.extension.OwnedRegistry owned,
            java.util.function.Supplier<java.util.Optional<com.caxture.manhuntuniversal.api.MatchSnapshot>> match,
            com.caxture.manhuntuniversal.client.TrackingClientPublisher clients) {
        extensions = new ExtendedTrackingController(plugin, this, configuration, languages, clients, owned, match, clock);
        return extensions.registry;
    }
    public LocatingService locating() {
        return extensions.locating;
    }
    public void applyDynamicSelection(Player player, com.caxture.manhuntuniversal.protocol.DynamicTrackingChoose choice) {
        if (extensions != null) extensions.choose(player, choice);
    }
    private final TrackingSelectionAuthorizationRegistry selectionAuthorizations =
            new TrackingSelectionAuthorizationRegistry();
    private final Map<UUID, StaticSearchState> staticSearches = new HashMap<>();
    private final Map<UUID, PortalSearchState> portalSearches = new HashMap<>();
    private final Map<UUID, TrackingTargetId> desiredTargets = new HashMap<>();
    private final Set<UUID> actionBarVisible = new HashSet<>();
    private final Map<UUID, TrackingDisplay> lastDisplays = new HashMap<>();
    private final Set<UUID> noSlotWarned = new HashSet<>();
    private TrackingSessionState state;
    private TrackingSettingsSnapshot settings;
    private BukkitTask searchTicker;
    private long portalVersion;
    private double displayRefreshSeconds = Double.NaN;
    private long displayRefreshTicks = 20;

    public CompassTrackingService(
            JavaPlugin plugin,
            GameManager gameManager,
            ConfigurationService configuration,
            LanguageService languages,
            TrackingSelectionPresenter selectionPresenter,
            PendingPlayerState pendingPlayers,
            Clock clock
    ) {
        this.plugin = plugin;
        this.server = plugin.getServer();
        this.gameManager = gameManager;
        this.configuration = configuration;
        this.languages = languages;
        this.selectionPresenter = selectionPresenter;
        this.pendingPlayers = pendingPlayers;
        this.clock = clock;
        this.portalEngine = new PortalSearchEngine((worldId, chunkX, chunkZ) -> {
            World world = server.getWorld(worldId);
            if (world == null) throw new IllegalStateException("Portal search world has unloaded: " + worldId);
            return PortalLocator.readChunk(world, chunkX, chunkZ);
        }, task -> server.getScheduler().runTaskAsynchronously(plugin, task), System::nanoTime,
                exception -> plugin.getLogger().log(java.util.logging.Level.WARNING,
                        "Portal tracking query failed", exception));
        this.nearbyStructures = new NearbyStructureProbe(new PaperStructureProbeSource(server), structureTargets,
                System::nanoTime, exception -> plugin.getLogger().log(java.util.logging.Level.WARNING,
                "Nearby structure metadata query failed", exception));
        // Keep existing bound-item identifiers independent of the plugin's display name.
        this.markerKey = new org.bukkit.NamespacedKey(ProtocolNamespace.NAMESPACE, "tracking_compass");
        this.sessionKey = new org.bukkit.NamespacedKey(ProtocolNamespace.NAMESPACE, "tracking_session");
        this.kindKey = new org.bukkit.NamespacedKey(ProtocolNamespace.NAMESPACE, "tracking_kind");
    }

    public void start(GameSession session) {
        start(session,Map.of(),Map.of());
    }
    private void start(GameSession session,Map<UUID,List<TrackingPosition>> knownPositions,Map<UUID,List<PortalPassage>> passages) {
        stopSearchTicker();
        clearRuntimeState();
        state = new TrackingSessionState(session.id(),knownPositions);
        state.restorePassages(passages);
        settings = session.settings().trackingSettings();
        if (extensions != null) extensions.begin(session);
        unlockAnnouncements.begin(session.id(), availability(session,
                session.startedAt().orElseGet(() -> Instant.now(clock))));
        for (var participant : session.participants()) {
            Player player = onlinePlayer(participant.id());
            if (player != null && !pendingPlayers.needsReset(participant.id())) {
                state.recordPosition(participant.id(), position(player.getLocation()));
            }
        }
        tick(session);
        if (gameManager.activeSession().orElse(null) != session || session.state() != SessionState.RUNNING) return;
        searchTicker = server.getScheduler().runTaskTimer(plugin, this::runSearchTick, 1L, 1L);
    }
    public Map<UUID,String> selectionSnapshot() { return extensions==null?Map.of():extensions.selectionSnapshot(); }
    public Map<UUID,List<TrackingPosition>> positionSnapshot() { return state==null?Map.of():state.positionSnapshot(); }
    public Map<UUID,List<PortalPassage>> passageSnapshot() { return state == null ? Map.of() : state.passageSnapshot(); }
    @Override public Optional<PositionHistory> history(UUID id) {
        if (state == null || runningSession().flatMap(game -> game.participant(id)).isEmpty()) return Optional.empty();
        var live = onlinePlayer(id);
        return Optional.of(state.history(id, live == null || pendingPlayers.needsReset(id)
                ? null : ExtendedTrackingController.point(live.getLocation())));
    }
    public void resume(GameSession session,Map<UUID,List<TrackingPosition>> positions,Map<UUID,String> selections,
                       Map<UUID,List<PortalPassage>> passages) {
        start(session,positions,passages);
        if(state==null||!state.sessionId().equals(session.id()))return;
        if(extensions!=null)extensions.restoreSelections(selections);
        tick(session);
    }

    public List<String> playersWithoutSpace(GameSession session, List<Player> players) {
        if (extensions != null) extensions.prepare(players);
        players.forEach(this::removeMarkedCompasses);
        return players.stream()
                .filter(player -> expectedKind(session, player.getUniqueId()).isPresent())
                .filter(player -> availableSlot(player.getInventory()) < 0)
                .map(Player::getName)
                .toList();
    }

    public void tick(GameSession session) {
        if(extensions!=null)extensions.samplePlayers();
        maintain(session);
        if (isTracking(session)) {
            refreshDistanceDisplays(session);
            tickSchedule.displayed();
        }
    }

    private void maintain(GameSession session) {
        if (!isTracking(session)) {
            return;
        }
        nearbyStructures.validateSpawners();
        if (extensions != null) extensions.advance(com.caxture.manhuntuniversal.api.tracking.TrackingChange.Source.NATURAL);
        for (var participant : session.participants()) {
            Player player = onlinePlayer(participant.id());
            if (player != null && !pendingPlayers.needsReset(participant.id())) {
                state.recordPosition(participant.id(), position(player.getLocation()));
            }
        }
        Instant now = Instant.now(clock);
        forcedNativeRefresh.addAll(deferredNativeRefresh.drain(now));
        TrackingAvailability availability = availability(session, now);
        List<TrackingTargetId> newlyUnlocked = extensions == null ? unlockAnnouncements.advance(availability) : List.of();
        for (var participant : session.participants()) {
            Player player = onlinePlayer(participant.id());
            if (player == null) {
                continue;
            }
            if (session.isRunnerAlive(participant.id()) && !pendingPlayers.needsReset(participant.id())) {
                for (TrackingTargetId target : newlyUnlocked) {
                    languages.send(player, "tracking.selection.unlocked",
                            Map.of("target", languages.text(player, target.languageKey())));
                }
            }
            if (extensions == null && session.isRunnerAlive(participant.id())
                    && !StructureUnlockPolicy.allows(state.runnerSelection(participant.id()), availability)) {
                state.setRunnerSelection(participant.id(), TrackingTargetId.NONE);
                invalidateStructureSearch(participant.id());
                languages.send(player, "tracking.selection.cleared");
            }
            TrackingCompassKind kind = expectedKind(session, participant.id()).orElse(null);
            boolean use = kind != null && configuration.coreEffect(com.caxture.manhuntuniversal.api.feature.CoreFeatureIds.TRACKING_COMPASS_USE,
                    player, player.getLocation(), "tracking-maintenance");
            if (use) coreUseDenied.remove(participant.id()); else coreUseDenied.add(participant.id());
            if (!TrackingAccessPolicy.mayUse(
                    true, pendingPlayers.needsReset(participant.id()), use)) {
                invalidateParticipant(participant.id());
                closeSelection(player);
                removeMarkedCompasses(player);
                clearActionBar(player);
                noSlotWarned.remove(participant.id());
                continue;
            }
            if (!ensureCompass(session, player, kind) || kind == null) {
                closeSelection(player);
                clearActionBar(player);
                continue;
            }
            selectionAuthorizations.current(participant.id()).ifPresent(authorization -> {
                if (canSelect(session, player)) {
                    selectionPresenter.update(player, session.id(), authorization.authorizationId(),
                            state.runnerSelection(participant.id()), availability);
                } else closeSelection(player);
            });
            TrackingDisplay display;
            if (extensions != null && extensions.overridden(participant.id())) {
                display = overrideDisplay(player, now, true);
            } else if (kind == TrackingCompassKind.HUNTER) {
                display = hunterDisplay(session, player);
            } else {
                if (extensions != null) extensions.maintain(player);
                TrackingTargetId desired = state.runnerSelection(participant.id());
                TrackingTargetId previous = desiredTargets.put(participant.id(), desired);
                if (previous != desired) {
                    invalidateStructureSearch(participant.id());
                    desiredTargets.put(participant.id(), desired);
                }
                display = extensions != null && extensions.handles(participant.id()) ? extendedDisplay(player, true)
                        : desired == TrackingTargetId.NONE
                        ? status("tracking.actionbar.runner-select-target")
                        : staticDisplay(player, desired, now);
            }
            applyDirection(player, display.direction(), display.invalidDirectionWorld());
            if (extensions != null) extensions.locationChanged(participant.id());
        }
    }

    /** Display-only: no inventory repair, selection update, locate request, or portal/structure probe. */
    private void refreshDistanceDisplays(GameSession session) {
        refreshDistanceDisplays(session, false);
    }

    private void keepDistanceDisplaysAlive(GameSession session) {
        refreshDistanceDisplays(session, true);
    }

    private void refreshDistanceDisplays(GameSession session, boolean keepAlive) {
        if (!isTracking(session)) return;
        for (var participant : session.participants()) {
            Player player = onlinePlayer(participant.id());
            if (player == null) continue;
            TrackingCompassKind kind = expectedKind(session, participant.id()).orElse(null);
            if (kind == null || coreUseDenied.contains(participant.id()) || pendingPlayers.needsReset(participant.id())
                    || !isCurrentCompass(heldCompass(player), session.id(), kind)) {
                clearActionBar(player);
                continue;
            }
            TrackingDisplay display = keepAlive ? lastDisplays.get(participant.id()) : null;
            if (display != null) {
                showActionBarIfHeld(session, player, kind, display);
                continue;
            }
            if (extensions != null && extensions.overridden(participant.id())) display = overrideDisplay(player, Instant.now(clock), false);
            else if (kind == TrackingCompassKind.HUNTER) display = hunterDisplay(session, player);
            else {
                TrackingTargetId selected = state.runnerSelection(participant.id());
                display = extensions != null && extensions.handles(participant.id()) ? extendedDisplay(player, false)
                        : selected == TrackingTargetId.NONE ? status("tracking.actionbar.runner-select-target")
                        : staticDisplay(player, selected, Instant.now(clock), false);
            }
            lastDisplays.put(participant.id(), display);
            if(extensions!=null&&extensions.playerOverride(participant.id()))applyDirection(player,display.direction(),display.invalidDirectionWorld());
            showActionBarIfHeld(session, player, kind, display);
        }
    }

    public void configurationChanged(BooleanConfigKey key) {
        if (key != BooleanConfigKey.RUNNER_COMPASS_ENABLED
                && key != BooleanConfigKey.HUNTER_COMPASS_ENABLED) {
            return;
        }
        GameSession session = runningSession().orElse(null);
        if (session == null) {
            return;
        }
        List<UUID> affected = key == BooleanConfigKey.RUNNER_COMPASS_ENABLED
                ? session.runnerIds() : session.hunterIds();
        affected.forEach(this::invalidateParticipant);
        if (key == BooleanConfigKey.RUNNER_COMPASS_ENABLED
                && !configuration.get(BooleanConfigKey.RUNNER_COMPASS_ENABLED)) {
            session.runnerIds().forEach(playerId -> {
                Player player = onlinePlayer(playerId);
                if (player != null) {
                    closeSelection(player);
                } else {
                    selectionAuthorizations.invalidate(playerId);
                    selectionPresenter.invalidate(playerId);
                }
            });
        }
        tick(session);
    }

    /** Invalidates only affected subscriptions; exact-input structure locations remain valid. */
    public void netherCoordinateScaleChanged() {
        if (state == null) return;
        for (var entry : List.copyOf(staticSearches.entrySet())) {
            UUID id = entry.getKey(); StaticSearchState search = entry.getValue();
            Player viewer = onlinePlayer(id); World target = server.getWorld(search.worldId());
            if (viewer == null || !com.caxture.manhuntuniversal.portal.NetherCoordinateScale.applies(viewer.getWorld(), target)) continue;
            state.invalidate(id);
            sharedStructures.cancel(id);
            staticSearches.put(id, new StaticSearchState(search.target(), search.worldId(), search.origin(), null,
                    search.searchedAt(), true, search.token()));
            deferredNativeRefresh.request(id, search.searchedAt().plusSeconds(extensionSettings().retargetCooldownSeconds()));
            lastDisplays.remove(id);
        }
        if (extensions != null) extensions.netherCoordinateScaleChanged();
    }

    public void playerChangedWorld(Player player, Location from) {
        if (state == null) {
            return;
        }
        recordPosition(player.getUniqueId(), from);
        recordCurrentPosition(player);
        invalidateParticipant(player.getUniqueId());
        runningSession().ifPresent(this::tick);
    }

    public void portalArrived(Player player, UUID source) {
        if (state != null) state.arrived(player.getUniqueId(), source, position(player.getLocation()), Instant.now(clock), searchCycle);
    }

    public void playerTeleported(Player player, Location from, Location to, boolean portal) {
        if (state == null) {
            return;
        }
        recordPosition(player.getUniqueId(), from);
        if (from == null || from.getWorld() == null || to == null || to.getWorld() == null
                || runningSession().flatMap(game -> game.participant(player.getUniqueId())).isEmpty()) return;
        state.teleport(player.getUniqueId(), position(from), position(to), portal, searchCycle);
        // A portal event contains an exit search origin. Only a successful world change supplies the arrival.
        if (from.getWorld().equals(to.getWorld()) && !portal) recordPosition(player.getUniqueId(), to);
        if (from != null && from.getWorld() != null
                && to != null && to.getWorld() != null
                && TrackingPolicy.shouldInvalidateForTeleport(position(from), position(to))) {
            invalidateParticipant(player.getUniqueId());
        }
    }

    public void playerQuit(Player player) {
        if (state != null) state.forgetTeleport(player.getUniqueId());
        if (extensions != null) extensions.observe(player);
        if (extensions != null) extensions.leave(player.getUniqueId());
        recordCurrentPosition(player);
        invalidateParticipant(player.getUniqueId());
        selectionAuthorizations.invalidate(player.getUniqueId());
        selectionPresenter.invalidate(player.getUniqueId());
        clearActionBar(player);
    }

    public void recordCurrentPosition(Player player) {
        if (state != null && runningSession().flatMap(value->value.participant(player.getUniqueId())).isPresent()) {
            state.recordPosition(player.getUniqueId(), position(player.getLocation()));
        }
    }

    public void playerJoined(Player player, GameSession activeSession) {
        if (activeSession == null
                || activeSession.state() != SessionState.RUNNING
                || activeSession.participant(player.getUniqueId()).isEmpty()
                || state == null
                || !state.sessionId().equals(activeSession.id())
                || pendingPlayers.needsReset(player.getUniqueId())) {
            invalidateParticipant(player.getUniqueId());
            closeSelection(player);
            removeMarkedCompasses(player);
            clearActionBar(player);
            return;
        }
        state.recordPosition(player.getUniqueId(), position(player.getLocation()));
        invalidateParticipant(player.getUniqueId());
        tick(activeSession);
    }

    public void openRunnerSelection(Player player) {
        GameSession session = runningSession().orElse(null);
        if (!canSelect(session, player)) {
            return;
        }
        if (extensions != null) { extensions.open(player); return; }
        TrackingSelectionAuthorizationRegistry.Authorization authorization =
                selectionAuthorizations.issue(player.getUniqueId(), session.id());
        selectionPresenter.show(player, session.id(), authorization.authorizationId(),
                state.runnerSelection(player.getUniqueId()), availability(session, Instant.now(clock)),
                selected -> applyRunnerSelection(
                        player, session.id(), authorization.authorizationId(), selected),
                () -> cancelRunnerSelection(player, session.id(), authorization.authorizationId()));
    }

    public void structureUnlockTimesChanged() {
        if (extensions != null) extensions.advance(com.caxture.manhuntuniversal.api.tracking.TrackingChange.Source.CONFIGURATION);
        runningSession().ifPresent(this::tick);
    }

    public void cancelRunnerSelection(Player player, UUID sessionId, long authorizationId) {
        if (extensions != null) extensions.cancelMenu(player, sessionId, authorizationId);
        if (selectionAuthorizations.consume(player.getUniqueId(), sessionId, authorizationId)) {
            selectionPresenter.close(player, sessionId, authorizationId);
        }
    }

    public void finish(GameSession session) {
        stopSearchTicker();
        for (var participant : session.participants()) {
            Player player = onlinePlayer(participant.id());
            if (player != null) {
                closeSelection(player);
                removeMarkedCompasses(player);
                clearActionBar(player);
            }
        }
        clearRuntimeState();
        state = null;
        settings = null;
    }

    public void shutdown() {
        stopSearchTicker();
        unlockAnnouncements.clear();
        for (Player player : server.getOnlinePlayers()) {
            closeSelection(player);
            removeMarkedCompasses(player);
            clearActionBar(player);
        }
        clearRuntimeState();
        state = null;
        settings = null;
    }

    public void cleanupStale(Player player) {
        GameSession session = runningSession().orElse(null);
        boolean participant = session != null
                && session.participant(player.getUniqueId()).isPresent()
                && !session.isEliminatedParticipant(player.getUniqueId());
        boolean stateMatches = session != null && state != null
                && state.sessionId().equals(session.id());
        if (TrackingAccessPolicy.cleanupRequired(
                session != null,
                participant,
                stateMatches,
                pendingPlayers.needsReset(player.getUniqueId()))) {
            invalidateParticipant(player.getUniqueId());
            closeSelection(player);
            removeMarkedCompasses(player);
            clearActionBar(player);
            noSlotWarned.remove(player.getUniqueId());
        }
    }

    public void runnerEliminated(Player player) {
        if(extensions!=null)extensions.control.clearPlayer(player.getUniqueId());
        invalidateParticipant(player.getUniqueId());
        closeSelection(player);
        removeMarkedCompasses(player);
        clearActionBar(player);
        noSlotWarned.remove(player.getUniqueId());
        runningSession().ifPresent(this::tick);
    }

    public boolean isMarkedCompass(ItemStack item) {
        if (item == null || item.getType() != Material.COMPASS || !item.hasItemMeta()) {
            return false;
        }
        return item.getItemMeta().getPersistentDataContainer()
                .has(markerKey, PersistentDataType.BYTE);
    }

    public boolean isCurrentCompassFor(Player player, ItemStack item) {
        GameSession session = runningSession().orElse(null);
        TrackingCompassKind expected = session == null
                ? null : expectedKind(session, player.getUniqueId()).orElse(null);
        return session != null && isCurrentCompass(item, session.id(), expected);
    }

    public boolean activeParticipant(Player player) {
        GameSession session = runningSession().orElse(null);
        return session != null
                && session.participant(player.getUniqueId()).isPresent()
                && !session.isEliminatedParticipant(player.getUniqueId())
                && state != null
                && state.sessionId().equals(session.id())
                && !pendingPlayers.needsReset(player.getUniqueId());
    }

    public Optional<UUID> activeSessionId() {
        return state == null ? Optional.empty() : Optional.of(state.sessionId());
    }

    public void ensureNextTick(Player player) {
        server.getScheduler().runTask(plugin, () -> {
            GameSession session = runningSession().orElse(null);
            if (session != null
                    && session.participant(player.getUniqueId()).isPresent()
                    && !session.isEliminatedParticipant(player.getUniqueId())
                    && !pendingPlayers.needsReset(player.getUniqueId())) {
                ensureCompass(session, player,
                        expectedKind(session, player.getUniqueId()).orElse(null));
            } else {
                cleanupStale(player);
            }
        });
    }

    public void applyRunnerSelection(
            Player player,
            UUID sessionId,
            long authorizationId,
            TrackingTargetId selected
    ) {
        if (selected == null || selected != TrackingTargetId.NONE && !selected.selectableByRunner()
                || selectionAuthorizations.current(player.getUniqueId()).filter(authorization ->
                        authorization.sessionId().equals(sessionId)
                                && authorization.authorizationId() == authorizationId).isEmpty()) {
            return;
        }
        GameSession session = runningSession().orElse(null);
        if (!canSelect(session, player) || !session.id().equals(sessionId)) {
            cancelRunnerSelection(player, sessionId, authorizationId);
            return;
        }
        // A forged or stale UI submission must never consume the valid menu capability.
        if (!StructureUnlockPolicy.allows(selected, availability(session, Instant.now(clock)))) return;
        if (!selectionAuthorizations.consume(player.getUniqueId(), sessionId, authorizationId)) return;
        selectionPresenter.close(player, sessionId, authorizationId);
        TrackingTargetId result = state.setRunnerSelection(player.getUniqueId(), selected);
        invalidateStructureSearch(player.getUniqueId());
        languages.send(player, result == TrackingTargetId.NONE
                ? "tracking.selection.cleared" : "tracking.selection.changed",
                result == TrackingTargetId.NONE ? Map.of()
                        : Map.of("target", languages.text(player, result.languageKey())));
        tick(session);
    }

    private boolean canSelect(GameSession session, Player player) {
        if (extensions != null) return session != null && (extensions.selectable(player.getUniqueId()) || extensions.visible(player.getUniqueId())) && extensionMaySelect(player, true);
        return session != null
                && configuration.coreEffect(com.caxture.manhuntuniversal.api.feature.CoreFeatureIds.TRACKING_COMPASS_USE,
                player, player.getLocation(), "tracking-selection")
                && configuration.get(BooleanConfigKey.RUNNER_COMPASS_ENABLED)
                && configuration.values().runnerStructureUnlockTimes().anyEnabled()
                && !pendingPlayers.needsReset(player.getUniqueId())
                && session.isRunnerAlive(player.getUniqueId())
                && state != null
                && state.sessionId().equals(session.id())
                && isCurrentCompass(heldCompass(player), session.id(), TrackingCompassKind.RUNNER);
    }

    private TrackingDisplay hunterDisplay(GameSession session, Player hunter) {
        TrackingPosition origin = position(hunter.getLocation());
        List<TrackingPlayerCandidate> candidates = new ArrayList<>();
        for (UUID runnerId : session.livingRunnerIds()) {
            Player runner = onlinePlayer(runnerId);
            boolean online = runner != null;
            Optional<TrackingPosition> actual = online
                    ? Optional.of(position(runner.getLocation()))
                    : state.latestPosition(runnerId);
            candidates.add(new TrackingPlayerCandidate(
                    runnerId,
                    session.participant(runnerId).map(participant -> participant.name()).orElse("?"),
                    online,
                    actual,
                    state.lastPosition(runnerId, hunter.getWorld().getUID())));
        }
        HunterTrackingTarget target = TrackingPolicy.nearestRunner(origin, candidates).orElse(null);
        if (target == null) {
            return new TrackingDisplay("tracking.actionbar.runner-unavailable", Map.of(), null, null);
        }
        World actualWorld = target.player().actualPosition()
                .map(TrackingPosition::worldId).map(server::getWorld).orElse(null);
        Location direction = location(target.direction());
        Map<String, String> placeholders = target.liveSameWorld()
                ? Map.of(
                "target", target.player().name(),
                "distance", Long.toString(TrackingPolicy.roundedDisplayDistance(
                        origin, target.direction())),
                "unit", languages.text(hunter, "unit.blocks"),
                "dimension", dimensionName(hunter, actualWorld))
                : Map.of(
                "target", target.player().name(),
                "dimension", dimensionName(hunter, actualWorld));
        return new TrackingDisplay(
                target.liveSameWorld()
                        ? "tracking.actionbar.hunter-live"
                        : "tracking.actionbar.hunter-last-known",
                placeholders,
                direction,
                null);
    }

    private TrackingDisplay staticDisplay(Player player, TrackingTargetId target, Instant now) {
        return staticDisplay(player, target, now, true);
    }

    private TrackingDisplay staticDisplay(Player player, TrackingTargetId target, Instant now, boolean allowSearch) {
        World targetWorld = chooseTargetWorld(player, target.targetWorldKind().orElseThrow());
        if (targetWorld == null) {
            return new TrackingDisplay(
                    "tracking.actionbar.not-found",
                    targetPlaceholders(player, target, null),
                    null,
                    null);
        }
        StaticSearchState search = staticSearches.get(player.getUniqueId());
        if (allowSearch) {
            boolean forced=forcedNativeRefresh.remove(player.getUniqueId());
            Location movementReference = movementReference(player, targetWorld);
            boolean movedEnough = search != null
                    && !search.searching()
                    && TrackingPolicy.shouldRetarget(position(search.origin()), position(movementReference),
                    search.searchedAt(), now, settings);
            if (forced || search == null || search.target() != target || !search.worldId().equals(targetWorld.getUID()) || movedEnough) {
                Location origin = forced || movedEnough ? movementReference : searchOrigin(player, targetWorld);
                enqueueStaticSearch(player, target, targetWorld, origin, now);
                search = staticSearches.get(player.getUniqueId());
            }
            if (player.getWorld().equals(targetWorld)) {
                if (target == TrackingTargetId.NETHER_FORTRESS && search != null && search.result() != null) {
                    nearbyStructures.requestTarget(new NearbyStructureProbe.Query(targetWorld.getUID(),
                            new PortalSearchCursor.Chunk(search.result().getBlockX() >> 4,
                                    search.result().getBlockZ() >> 4), target));
                }
                int x = player.getLocation().getBlockX() >> 4, z = player.getLocation().getBlockZ() >> 4;
                for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                    nearbyStructures.request(new NearbyStructureProbe.Query(targetWorld.getUID(),
                            new PortalSearchCursor.Chunk(x + dx, z + dz), target));
                }
            }
        }
        Location result = search == null ? null : search.result();
        if (player.getWorld().equals(targetWorld)) {
            PortalPoint fallback = result == null ? null : point(result);
            result = structureTargets.nearest(target, position(player.getLocation()), fallback, settings.searchRadiusBlocks())
                    .map(this::location).orElse(null);
        }
        if (result == null && (search == null || search.searching())) {
            return new TrackingDisplay(
                    "tracking.actionbar.searching",
                    targetPlaceholders(player, target, targetWorld),
                    null,
                    targetWorld);
        }
        if (result == null) {
            return new TrackingDisplay(
                    "tracking.actionbar.not-found",
                    targetPlaceholders(player, target, targetWorld),
                    null,
                    targetWorld);
        }
        if (player.getWorld().equals(targetWorld)) {
            return located(player, target, result, targetWorld);
        }
        PortalSearchState portal = allowSearch ? ensurePortalSearch(player, now) : portalSearches.get(player.getUniqueId());
        if (portal != null && portal.result() != null) {
            return new TrackingDisplay(
                    "tracking.actionbar.cross-dimension",
                    Map.of(
                            "target", languages.text(player, target.languageKey()),
                            "dimension", dimensionName(player, targetWorld)),
                    portal.result(),
                    null);
        }
        String key = portal != null && portal.searching()
                ? "tracking.actionbar.searching-portal"
                : "tracking.actionbar.no-portal";
        return new TrackingDisplay(
                key,
                targetPlaceholders(player, target, targetWorld),
                null,
                targetWorld);
    }

    private void enqueueStaticSearch(
            Player player,
            TrackingTargetId target,
            World world,
            Location origin,
            Instant now
    ) {
        TrackingSearchToken token = state.newSearch(player.getUniqueId(), target, world.getUID());
        StaticSearchState previous = staticSearches.get(player.getUniqueId());
        Location oldResult = previous != null
                && previous.target() == target
                && previous.worldId().equals(world.getUID())
                ? previous.result() : null;
        staticSearches.put(player.getUniqueId(), new StaticSearchState(
                target, world.getUID(), origin, oldResult, now, true, token));
        StructureSearchKey key = new StructureSearchKey(world.getUID(), target,
                origin.getX(), origin.getY(), origin.getZ(), searchRadiusChunks());
        var work = sharedStructures.request(player.getUniqueId(), key, result -> {
            World liveWorld = server.getWorld(key.worldId());
            if (liveWorld != null) completeStatic(token, origin,
                    result.map(point -> location(liveWorld, point)).orElse(null), Instant.now(clock));
        });
        scheduleStructure(work, world, target, origin);
    }

    private void scheduleStructure(SharedSearchCache<StructureSearchKey, PortalPoint>.Work work, World world,
                                   TrackingTargetId target, Location origin) {
        if (work == null) return;
        TrackingSearchQueue.Request request = searchQueue.replace(
                work.id(), TrackingSearchQueue.Lane.STATIC);
        if (target == TrackingTargetId.VILLAGE) {
            VillageAccumulator accumulator = new VillageAccumulator(work, origin);
            for (Structure village : VILLAGES) {
                searchQueue.add(
                        request,
                        () -> runStructureStep(work, world, () -> locateVillagePart(world, village, accumulator)));
            }
            return;
        }
        searchQueue.add(
                request,
                () -> runStructureStep(work, world, () -> completeSingleSearch(world, target, work, origin)));
    }

    // The subscriber is a fresh job UUID, never a player UUID. All work shares the existing budgets.
    @Override public void queryNative(UUID subscriber, LocationQuery query, BiConsumer<Optional<PortalPoint>, Boolean> callback) {
        World world = Objects.requireNonNull(server.getWorld(query.origin().worldId()));
        var p = query.origin();
        Location origin = new Location(world, p.x(), p.y(), p.z());
        if (query.targetId().equals(LocationQuery.NETHER_PORTAL)) {
            portalEngine.requestChecked(subscriber, new PortalSearchEngine.Query(p.worldId(), point(origin), query.radiusBlocks()), callback);
            return;
        }
        TrackingTargetId target = ExtendedTrackingController.nativeTarget(query.targetId());
        var key = new StructureSearchKey(p.worldId(), target, p.x(), p.y(), p.z(), Math.ceilDiv(query.radiusBlocks(), 16));
        scheduleStructure(sharedStructures.requestChecked(subscriber, key, callback), world, target, origin);
    }

    @Override public void cancelQuery(UUID subscriber) {
        sharedStructures.cancel(subscriber);
        portalEngine.cancel(subscriber);
    }

    @Override public boolean supports(LocationQuery query) {
        if (settings == null || query.radiusBlocks() > settings.searchRadiusBlocks()) return false;
        var origin = query.origin();
        World world = server.getWorld(origin.worldId());
        if (world == null || Math.abs(origin.x()) > 30_000_000 || Math.abs(origin.z()) > 30_000_000
                || Math.abs(origin.y()) > 30_000_000) return false;
        var kind = worldKind(world);
        if (query.targetId().equals(LocationQuery.NETHER_PORTAL))
            return kind == TrackingWorldKind.NETHER || kind == TrackingWorldKind.OVERWORLD;
        var target = ExtendedTrackingController.nativeTarget(query.targetId());
        if (target != TrackingTargetId.NONE)
            return ExtendedTrackingController.id(target).equals(query.targetId()) && target.targetWorldKind().orElseThrow() == kind;
        var def = extensions.registry.definition(query.targetId()).orElse(null);
        if (def == null) return false;
        return switch (def.world().mode()) {
            case CURRENT -> true;
            case FIXED -> def.world().fixedWorldId().orElseThrow().equals(origin.worldId());
            case NETHER -> kind == TrackingWorldKind.NETHER;
            case OVERWORLD -> kind == TrackingWorldKind.OVERWORLD;
            case END -> kind == TrackingWorldKind.END;
        };
    }

    private static NearbyStructureProbe.Query probe(UUID world, TrackingTargetId target, PortalPoint point) {
        return new NearbyStructureProbe.Query(world, new PortalSearchCursor.Chunk(point.x() >> 4, point.z() >> 4), target);
    }

    // Empty means the no-generation metadata probe is still in flight.
    @Override public Optional<LocateResult> queryResult(LocationQuery query, Optional<PortalPoint> result, boolean probeStarted) {
        var p = query.origin();
        World world = server.getWorld(p.worldId());
        if (world == null) return Optional.of(LocateResult.failed("World unloaded"));
        if (query.targetId().equals(LocationQuery.NETHER_PORTAL)) {
            if (result.isEmpty()) return Optional.of(LocateResult.notFound("No portal in range"));
            PortalPoint portal = result.get();
            if (world.isChunkLoaded(portal.x() >> 4, portal.z() >> 4)
                    && world.getBlockAt(portal.x(), portal.y(), portal.z()).getType() != Material.NETHER_PORTAL) {
                portalBlocksChanged(world, portal.x(), portal.z());
                return Optional.of(LocateResult.failed("Portal invalidated"));
            }
            return Optional.of(LocateResult.found(new WorldPosition(p.worldId(), portal.x(), portal.y(), portal.z()), query.targetId()));
        }
        var target = ExtendedTrackingController.nativeTarget(query.targetId());
        if (result.isPresent()) {
            var probe = probe(p.worldId(), target, result.get());
            if (!probeStarted) nearbyStructures.requestTarget(probe);
            if (nearbyStructures.pending(probe)) return Optional.empty();
        }
        var origin = new TrackingPosition(p.worldId(), worldKind(world), p.x(), p.y(), p.z());
        var best = structureTargets.nearest(target, origin, result.orElse(null), query.radiusBlocks()).orElse(null);
        if (best == null || Math.hypot(best.x()-p.x(), best.z()-p.z()) > query.radiusBlocks())
            return Optional.of(LocateResult.notFound("No structure in range"));
        var destination = new WorldPosition(p.worldId(), best.x(), best.y(), best.z());
        return Optional.of(new LocateResult(LocateResult.Status.FOUND, Optional.of(destination), query.targetId(), "",
                structureTargets.bounds(target, best)));
    }

    @Override public Optional<StructureBounds> knownBounds(UUID player) {
        var snapshot = extensions.registry.snapshot(player).orElse(null);
        if (snapshot == null || snapshot.destination().isEmpty()) return Optional.empty();
        if (extensions.handles(player)) return extensions.result(player).flatMap(LocateResult::bounds);
        var target = ExtendedTrackingController.nativeTarget(snapshot.targetId().orElse(null));
        if (target == TrackingTargetId.NONE) return Optional.empty();
        WorldPosition pos = snapshot.destination().get();
        var world = server.getWorld(pos.worldId());
        if (world == null) return Optional.empty();
        return structureTargets.bounds(target, new TrackingPosition(pos.worldId(), worldKind(world), pos.x(), pos.y(), pos.z()));
    }

    private void runStructureStep(SharedSearchCache<StructureSearchKey, PortalPoint>.Work work,
                                  World world, Runnable step) {
        if (!work.active()) return;
        if (server.getWorld(world.getUID()) != world) {
            work.fail();
            return;
        }
        try { step.run(); }
        catch (RuntimeException exception) {
            work.fail();
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Structure tracking query failed", exception);
        }
    }

    private void locateVillagePart(
            World world,
            Structure village,
            VillageAccumulator accumulator
    ) {
        if (!accumulator.work().active()) {
            return;
        }
        var result = world.locateNearestStructure(
                accumulator.origin(), village, accumulator.work().key().radiusChunks(), false);
        if (result != null) {
            Location location = result.getLocation();
            if (accumulator.best() == null
                    || horizontalDistance(accumulator.origin(), location)
                    < horizontalDistance(accumulator.origin(), accumulator.best())) {
                accumulator.best(location);
            }
        }
        accumulator.completeOne();
        if (accumulator.remaining() == 0) {
            accumulator.work().complete(Optional.ofNullable(accumulator.best()).map(CompassTrackingService::point));
        }
    }

    private void completeSingleSearch(
            World world,
            TrackingTargetId target,
            SharedSearchCache<StructureSearchKey, PortalPoint>.Work work,
            Location origin
    ) {
        if (!work.active()) {
            return;
        }
        Location result = switch (target) {
            case NETHER_FORTRESS -> locationOf(world.locateNearestStructure(
                    origin, Structure.FORTRESS, work.key().radiusChunks(), false));
            case BASTION_REMNANT -> locationOf(world.locateNearestStructure(
                    origin, Structure.BASTION_REMNANT, work.key().radiusChunks(), false));
            case TRIAL_CHAMBERS -> locationOf(world.locateNearestStructure(
                    origin, Structure.TRIAL_CHAMBERS, work.key().radiusChunks(), false));
            default -> null;
        };
        work.complete(Optional.ofNullable(result).map(CompassTrackingService::point));
    }

    private void completeStatic(
            TrackingSearchToken token,
            Location origin,
            Location result,
            Instant searchedAt
    ) {
        if (state == null || !state.isCurrent(token)) {
            return;
        }
        if (result != null) {
            structureTargets.recordPoint(token.worldId(), token.target(), point(result));
            nearbyStructures.requestTarget(probe(token.worldId(), token.target(), point(result)));
        }
        staticSearches.put(token.playerId(), new StaticSearchState(
                token.target(), token.worldId(), origin, result, searchedAt, false, token));
    }

    private PortalSearchState ensurePortalSearch(Player player, Instant now) {
        PortalSearchState portal = portalSearches.get(player.getUniqueId());
        TrackingPosition current = position(player.getLocation());
        boolean invalidPortal = portal != null
                && portal.result() != null
                && portal.result().getWorld() != null
                && portal.result().getWorld().isChunkLoaded(
                portal.result().getBlockX() >> 4, portal.result().getBlockZ() >> 4)
                && portal.result().getBlock().getType() != Material.NETHER_PORTAL;
        boolean needsSearch = portal == null
                || !portal.worldId().equals(player.getWorld().getUID())
                || invalidPortal
                || (!portal.searching() && TrackingPolicy.shouldRetarget(
                position(portal.origin()), current, portal.searchedAt(), now, settings));
        if (!needsSearch) {
            return portal;
        }
        long version = ++portalVersion;
        Location origin = player.getLocation().clone();
        Location oldResult = !invalidPortal && portal != null
                && portal.worldId().equals(player.getWorld().getUID())
                ? portal.result() : null;
        if (invalidPortal) portalBlocksChanged(player.getWorld(),
                portal.result().getBlockX(), portal.result().getBlockZ());
        PortalSearchState requested = new PortalSearchState(
                player.getWorld().getUID(), origin, oldResult, now, true, version);
        portalSearches.put(player.getUniqueId(), requested);
        UUID playerId = player.getUniqueId();
        UUID worldId = player.getWorld().getUID();
        portalEngine.request(playerId, new PortalSearchEngine.Query(worldId, point(origin),
                settings.searchRadiusBlocks()), result -> {
            PortalSearchState stillCurrent = portalSearches.get(playerId);
            World liveWorld = server.getWorld(worldId);
            if (liveWorld != null && stillCurrent != null && stillCurrent.version() == version) {
                Location found = result.map(value -> location(liveWorld, value)).orElse(null);
                if (found != null && liveWorld.isChunkLoaded(found.getBlockX() >> 4, found.getBlockZ() >> 4)
                        && found.getBlock().getType() != Material.NETHER_PORTAL) {
                    portalBlocksChanged(liveWorld, found.getBlockX(), found.getBlockZ());
                    found = null;
                }
                portalSearches.put(playerId, new PortalSearchState(
                        worldId, origin, found, Instant.now(clock), false, version));
            }
        });
        return portalSearches.get(playerId);
    }

    private World chooseTargetWorld(Player player, TrackingWorldKind kind) {
        if (worldKind(player.getWorld()) == kind) {
            return player.getWorld();
        }
        World recent = state.recentWorld(player.getUniqueId(), kind)
                .map(server::getWorld).orElse(null);
        if (recent != null) {
            return recent;
        }
        return server.getWorlds().stream()
                .filter(world -> worldKind(world) == kind)
                .findFirst()
                .orElse(null);
    }

    private Location searchOrigin(Player player, World targetWorld) {
        return TrackingCoordinateProjection.origin(player.getLocation(), targetWorld,
                state.lastPosition(player.getUniqueId(), targetWorld.getUID()),
                configuration.get(com.caxture.manhuntuniversal.config.IntConfigKey.NETHER_COORDINATE_SCALE), server.getMaxWorldSize());
    }

    private Location movementReference(Player player, World targetWorld) {
        return TrackingCoordinateProjection.reference(player.getLocation(), targetWorld,
                state.lastPosition(player.getUniqueId(), targetWorld.getUID()),
                configuration.get(com.caxture.manhuntuniversal.config.IntConfigKey.NETHER_COORDINATE_SCALE), server.getMaxWorldSize());
    }

    private TrackingDisplay located(
            Player viewer,
            TrackingTargetId target,
            Location targetLocation,
            World displayWorld
    ) {
        long distance = TrackingPolicy.roundedDisplayDistance(
                position(viewer.getLocation()), position(targetLocation));
        return new TrackingDisplay("tracking.actionbar.same-dimension", Map.of(
                "target", languages.text(viewer, target.languageKey()),
                "distance", Long.toString(distance),
                "unit", languages.text(viewer, "unit.blocks"),
                "dimension", dimensionName(viewer, displayWorld)), targetLocation, null);
    }

    private TrackingDisplay status(String key) {
        return new TrackingDisplay(key, Map.of(), null, null);
    }

    private Map<String, String> targetPlaceholders(
            Player player,
            TrackingTargetId target,
            World world
    ) {
        return Map.of(
                "target", languages.text(player, target.languageKey()),
                "dimension", dimensionName(player, world));
    }

    private String dimensionName(Player player, World world) {
        return languages.text(player, "tracking.dimension." + (world == null
                ? "unknown"
                : worldKind(world).name().toLowerCase(java.util.Locale.ROOT)));
    }

    private boolean ensureCompass(
            GameSession session,
            Player player,
            TrackingCompassKind expectedKind
    ) {
        if (session.participant(player.getUniqueId()).isEmpty() || expectedKind == null) {
            removeMarkedCompasses(player);
            noSlotWarned.remove(player.getUniqueId());
            return false;
        }
        if (pendingPlayers.needsReset(player.getUniqueId())) {
            closeSelection(player);
            removeMarkedCompasses(player);
            clearActionBar(player);
            noSlotWarned.remove(player.getUniqueId());
            return false;
        }
        if (!configuration.coreEffect(com.caxture.manhuntuniversal.api.feature.CoreFeatureIds.TRACKING_COMPASS_GRANT,
                player, player.getLocation(), "compass-maintenance")) return false;
        PlayerInventory inventory = player.getInventory();
        ItemStack keptCompass = null;
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            ItemStack item = inventory.getItem(slot);
            if (!isMarkedCompass(item)) {
                continue;
            }
            if (keptCompass == null
                    && allowedInventorySlot(slot)
                    && isCurrentCompass(item, session.id(), expectedKind)) {
                keptCompass = item;
                keptCompass.setAmount(1);
            } else {
                inventory.setItem(slot, null);
            }
        }
        if (isMarkedCompass(player.getItemOnCursor())) {
            player.setItemOnCursor(null);
        }
        if (keptCompass != null) {
            refreshCompassPresentation(keptCompass, player, expectedKind);
            noSlotWarned.remove(player.getUniqueId());
            return true;
        }
        int slot = availableSlot(inventory);
        if (slot < 0) {
            if (noSlotWarned.add(player.getUniqueId())) {
                languages.send(player, "tracking.compass.no-space");
            }
            return false;
        }
        inventory.setItem(slot, createCompass(player, session.id(), expectedKind));
        noSlotWarned.remove(player.getUniqueId());
        return true;
    }

    private ItemStack createCompass(
            Player player,
            UUID sessionId,
            TrackingCompassKind kind
    ) {
        ItemStack compass = new ItemStack(Material.COMPASS);
        CompassMeta meta = (CompassMeta) compass.getItemMeta();
        meta.getPersistentDataContainer().set(markerKey, PersistentDataType.BYTE, (byte) 1);
        meta.getPersistentDataContainer().set(
                sessionKey, PersistentDataType.STRING, sessionId.toString());
        meta.getPersistentDataContainer().set(kindKey, PersistentDataType.STRING, kind.id());
        compass.setItemMeta(meta);
        refreshCompassPresentation(compass, player, kind);
        return compass;
    }

    private void refreshCompassPresentation(
            ItemStack compass,
            Player player,
            TrackingCompassKind kind
    ) {
        if (!(compass.getItemMeta() instanceof CompassMeta meta)) {
            return;
        }
        var names = languages.item(player, "core:compass.name", false, List.of(languages.component(player, "tracking.compass.name", Map.of())));
        meta.itemName(names.isEmpty() ? Component.empty() : names.getFirst());
        boolean controlled = extensions != null && extensions.overridden(player.getUniqueId());
        boolean selectable = controlled && extensions.selectable(player.getUniqueId());
        List<Component> lore = (selectable ? TrackingCompassKind.RUNNER.loreKeys(false) : kind.loreKeys(controlled)).stream()
                .map(key -> languages.component(player, key, Map.of()))
                .toList();
        meta.lore(languages.item(player, "core:compass.lore", true, lore));
        meta.setEnchantmentGlintOverride(true);
        compass.setItemMeta(meta);
    }

    private static int availableSlot(PlayerInventory inventory) {
        ItemStack preferred = inventory.getItem(PREFERRED_HOTBAR_SLOT);
        if (preferred == null || preferred.getType().isAir()) {
            return PREFERRED_HOTBAR_SLOT;
        }
        for (int slot = 0; slot < 36; slot++) {
            ItemStack item = inventory.getItem(slot);
            if (item == null || item.getType().isAir()) {
                return slot;
            }
        }
        ItemStack offhand = inventory.getItem(OFFHAND_SLOT);
        return offhand == null || offhand.getType().isAir() ? OFFHAND_SLOT : -1;
    }

    private static boolean allowedInventorySlot(int slot) {
        return (slot >= 0 && slot < 36) || slot == OFFHAND_SLOT;
    }

    private void removeMarkedCompasses(Player player) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isMarkedCompass(inventory.getItem(slot))) {
                inventory.setItem(slot, null);
            }
        }
        if (isMarkedCompass(player.getItemOnCursor())) {
            player.setItemOnCursor(null);
        }
    }

    private void showActionBarIfHeld(
            GameSession session,
            Player player,
            TrackingCompassKind kind,
            TrackingDisplay display
    ) {
        if (!isCurrentCompass(heldCompass(player), session.id(), kind)) {
            clearActionBar(player);
            return;
        }
        languages.actionbar(player, "core:tracking.actionbar", languages.component(
                player, display.messageKey(), display.placeholders()));
        actionBarVisible.add(player.getUniqueId());
    }

    private ItemStack heldCompass(Player player) {
        ItemStack main = player.getInventory().getItemInMainHand();
        if (isMarkedCompass(main)) {
            return main;
        }
        return player.getInventory().getItemInOffHand();
    }

    private void clearActionBar(Player player) {
        lastDisplays.remove(player.getUniqueId());
        if (actionBarVisible.remove(player.getUniqueId())) {
            player.sendActionBar(Component.empty());
        }
    }

    private void applyDirection(Player player, Location direction, World invalidDirectionWorld) {
        for (ItemStack item : player.getInventory().getContents()) {
            if (!isMarkedCompass(item)) {
                continue;
            }
            CompassMeta meta = (CompassMeta) item.getItemMeta();
            Location lodestone = direction;
            if(lodestone==null&&extensions!=null&&extensions.overridden(player.getUniqueId())) {
                TrackingCompassDirection.pause(meta);item.setItemMeta(meta);continue;
            }
            if (lodestone == null
                    && invalidDirectionWorld != null
                    && !invalidDirectionWorld.equals(player.getWorld())) {
                lodestone = invalidDirectionWorld.getSpawnLocation();
            }
            if (lodestone == null && invalidDirectionWorld != null) {
                lodestone = server.getWorlds().stream()
                        .filter(world -> !world.equals(player.getWorld()))
                        .map(World::getSpawnLocation)
                        .findFirst()
                        .orElse(null);
            }
            if (lodestone == null) {
                meta.clearLodestone();
            } else {
                meta.setLodestone(lodestone);
                meta.setLodestoneTracked(false);
            }
            item.setItemMeta(meta);
        }
    }

    private boolean isCurrentCompass(
            ItemStack item,
            UUID activeSessionId,
            TrackingCompassKind expectedKind
    ) {
        if (!isMarkedCompass(item)) {
            return false;
        }
        var data = item.getItemMeta().getPersistentDataContainer();
        String storedSession = data.get(sessionKey, PersistentDataType.STRING);
        String storedKind = data.get(kindKey, PersistentDataType.STRING);
        return TrackingCompassIdentity.classify(
                true, storedSession, storedKind, activeSessionId, expectedKind)
                == TrackingCompassIdentity.Kind.CURRENT;
    }

    private Optional<TrackingCompassKind> expectedKind(GameSession session, UUID playerId) {
        if(startupHeld.test(playerId))return Optional.empty();
        if (session.isEliminatedParticipant(playerId)) return Optional.empty();
        Role role = session.roleOf(playerId).orElse(null);
        if(extensions!=null&&extensions.overridden(playerId)&&role!=null)return Optional.of(role==Role.RUNNER?TrackingCompassKind.RUNNER:TrackingCompassKind.HUNTER);
        if (role == Role.RUNNER
                && configuration.get(BooleanConfigKey.RUNNER_COMPASS_ENABLED)
                && (extensions == null ? configuration.values().runnerStructureUnlockTimes().anyEnabled() : extensions.visible(playerId))) {
            return Optional.of(TrackingCompassKind.RUNNER);
        }
        if (role == Role.HUNTER
                && configuration.get(BooleanConfigKey.HUNTER_COMPASS_ENABLED)) {
            return Optional.of(TrackingCompassKind.HUNTER);
        }
        return Optional.empty();
    }

    private TrackingAvailability availability(GameSession session, Instant now) {
        return StructureUnlockPolicy.availability(configuration.values().runnerStructureUnlockTimes(),
                session.startedAt().orElse(now), now);
    }

    private void closeSelection(Player player) {
        if (extensions != null) extensions.closeMenu(player);
        selectionAuthorizations.invalidate(player.getUniqueId()).ifPresent(authorization ->
                selectionPresenter.close(
                        player,
                        authorization.sessionId(),
                        authorization.authorizationId()));
    }

    private void invalidateStructureSearch(UUID playerId) {
        // Portal lookup depends on the viewer's world/position, not the selected structure.
        if (state != null) {
            state.invalidate(playerId);
        }
        staticSearches.remove(playerId);
        desiredTargets.remove(playerId);
        sharedStructures.cancel(playerId);
    }

    private void invalidateParticipant(UUID playerId) {
        deferredNativeRefresh.cancel(playerId);forcedNativeRefresh.remove(playerId);
        if (extensions != null) extensions.invalidatePlayer(playerId);
        if (state != null) {
            state.invalidate(playerId);
        }
        staticSearches.remove(playerId);
        portalSearches.remove(playerId);
        desiredTargets.remove(playerId);
        sharedStructures.cancel(playerId);
        portalEngine.cancel(playerId);
    }

    /** Coalesces physics/create/break events and waits for vanilla POI updates before invalidation. */
    public void portalBlocksChanged(World world, int blockX, int blockZ) {
        if (state == null) return;
        int chunkX = blockX >> 4;
        int chunkZ = blockZ >> 4;
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            pendingPortalChanges.mark(world.getUID(), chunkX + x, chunkZ + z, searchCycle);
        }
    }

    public void worldUnloaded(UUID worldId) {
        if (extensions != null) extensions.unload(worldId);
        Set<UUID> affected = new HashSet<>();
        staticSearches.forEach((id, search) -> { if (search.worldId().equals(worldId)) affected.add(id); });
        portalSearches.forEach((id, search) -> { if (search.worldId().equals(worldId)) affected.add(id); });
        affected.forEach(this::invalidateParticipant);
        sharedStructures.invalidateMatching(key -> key.worldId().equals(worldId));
        portalEngine.invalidateWorld(worldId);
        pendingPortalChanges.removeWorld(worldId);
        nearbyStructures.unload(worldId);
    }

    private void flushPortalChanges() {
        boolean changed = false;
        for (var entry : pendingPortalChanges.drain(searchCycle).entrySet()) {
            UUID worldId = entry.getKey();
            for (UUID playerId : List.copyOf(portalSearches.keySet())) {
                if (portalSearches.get(playerId).worldId().equals(worldId)) {
                    portalSearches.remove(playerId);
                    portalEngine.cancel(playerId);
                }
            }
            if (extensions != null) extensions.locating.invalidate(q -> q.origin().worldId().equals(worldId)
                    && q.targetId().equals(LocationQuery.NETHER_PORTAL));
            portalEngine.invalidateChunks(worldId, entry.getValue());
            changed = true;
        }
        if (changed) runningSession().ifPresent(this::tick);
    }

    private void runSearchTick() {
        searchCycle++;
        flushPortalChanges();
        searchQueue.runOne();
        portalEngine.tick();
        nearbyStructures.tick();
        if (extensions != null) extensions.tick();
        var due = tickSchedule.advance(distanceRefreshTicks());
        if (extensions!=null) {
            if(due.display())extensions.samplePlayers();
            else if(due.maintenance())for(Player player:server.getOnlinePlayers())extensions.observe(player);
        }
        if (due.maintenance()) runningSession().ifPresent(this::maintain);
        if (due.display()) runningSession().ifPresent(this::refreshDistanceDisplays);
        else if (due.keepAlive()) runningSession().ifPresent(this::keepDistanceDisplaysAlive);
    }

    private long distanceRefreshTicks() {
        var key = DecimalConfigKey.TRACKING_DISTANCE_REFRESH_SECONDS;
        double current = configuration.get(key);
        if (Double.compare(current, displayRefreshSeconds) != 0) {
            displayRefreshSeconds = current;
            displayRefreshTicks = key.refreshTicks(current);
        }
        return displayRefreshTicks;
    }

    private boolean isTracking(GameSession session) {
        return state != null
                && state.sessionId().equals(session.id())
                && session.state() == SessionState.RUNNING;
    }

    private Optional<GameSession> runningSession() {
        return gameManager.activeSession()
                .filter(session -> session.state() == SessionState.RUNNING);
    }

    private void stopSearchTicker() {
        if (searchTicker != null) {
            searchTicker.cancel();
            searchTicker = null;
        }
    }

    private void clearRuntimeState() {
        deferredNativeRefresh.clear();forcedNativeRefresh.clear();
        if (extensions != null) extensions.end();
        coreUseDenied.clear();
        sharedStructures.clear();
        portalEngine.clear();
        nearbyStructures.clear();
        tickSchedule.clear();
        pendingPortalChanges.clear();
        searchCycle = 0;
        searchQueue.clear();
        staticSearches.clear();
        portalSearches.clear();
        desiredTargets.clear();
        selectionAuthorizations.clear();
        actionBarVisible.clear();
        lastDisplays.clear();
        noSlotWarned.clear();
        portalVersion = 0;
        displayRefreshSeconds = Double.NaN;
    }

    private void recordPosition(UUID playerId, Location location) {
        if (location != null && location.getWorld() != null && runningSession().flatMap(value->value.participant(playerId)).isPresent()) {
            state.recordPosition(playerId, position(location));
        }
    }

    private TrackingPosition position(Location location) {
        World world = Objects.requireNonNull(location.getWorld(), "location world");
        return new TrackingPosition(
                world.getUID(), worldKind(world),
                location.getX(), location.getY(), location.getZ());
    }

    private Location location(TrackingPosition position) {
        World world = server.getWorld(position.worldId());
        return world == null
                ? null
                : new Location(world, position.x(), position.y(), position.z());
    }

    private Player onlinePlayer(UUID playerId) {
        Player player = server.getPlayer(playerId);
        return player != null && player.isOnline() ? player : null;
    }

    private int searchRadiusChunks() {
        return Math.ceilDiv(settings.searchRadiusBlocks(), 16);
    }

    private static TrackingWorldKind worldKind(World world) {
        return switch (world.getEnvironment()) {
            case NORMAL -> TrackingWorldKind.OVERWORLD;
            case NETHER -> TrackingWorldKind.NETHER;
            case THE_END -> TrackingWorldKind.END;
            default -> TrackingWorldKind.OTHER;
        };
    }

    private static Location locationOf(org.bukkit.util.StructureSearchResult result) {
        return result == null ? null : result.getLocation();
    }

    private static PortalPoint point(Location location) {
        return new PortalPoint(location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }

    private static Location location(World world, PortalPoint point) {
        return new Location(world, point.x(), point.y(), point.z());
    }

    private static double horizontalDistance(Location first, Location second) {
        double x = first.getX() - second.getX();
        double z = first.getZ() - second.getZ();
        return Math.hypot(x, z);
    }

    boolean extensionMaySelect(Player player, boolean held) {
        GameSession session = runningSession().orElse(null);
        UUID id = player.getUniqueId();
        if (session == null || state == null || !state.sessionId().equals(session.id()) || player.isDead()
                || pendingPlayers.needsReset(id) || startupHeld.test(id) || session.isEliminatedParticipant(id)) return false;
        boolean task = extensions != null && extensions.selectable(id);
        if (!task && (!session.isRunnerAlive(id) || extensions != null && extensions.overridden(id)
                || !configuration.get(BooleanConfigKey.RUNNER_COMPASS_ENABLED))) return false;
        TrackingCompassKind kind = session.isRunnerAlive(id) ? TrackingCompassKind.RUNNER : TrackingCompassKind.HUNTER;
        return session.participant(id).isPresent()
                && (!held || isCurrentCompass(player.getInventory().getItemInMainHand(), session.id(), kind))
                && configuration.coreEffect(com.caxture.manhuntuniversal.api.feature.CoreFeatureIds.TRACKING_COMPASS_USE,
                        player, player.getLocation(), held ? "tracking-selection" : "tracking-api");
    }
    boolean extensionMayControl(UUID id) {
        if(startupHeld.test(id))return false;
        var session=runningSession().orElse(null);if(session==null||state==null||session.participant(id).isEmpty()||session.isEliminatedParticipant(id))return false;
        Player live=onlinePlayer(id);return live==null||!live.isDead()&&!pendingPlayers.needsReset(id)
                &&configuration.coreEffect(com.caxture.manhuntuniversal.api.feature.CoreFeatureIds.TRACKING_COMPASS_USE,live,live.getLocation(),"tracking-override");
    }
    com.caxture.manhuntuniversal.config.TrackingSettings extensionSettings() {
        return settings == null ? configuration.values().trackingSettings() : new com.caxture.manhuntuniversal.config.TrackingSettings(
                settings.retargetDistanceBlocks(), settings.retargetCooldownSeconds(), settings.searchRadiusBlocks());
    }
    Location extensionOrigin(Player player, com.caxture.manhuntuniversal.api.tracking.TrackingWorld destination) {
        World world = switch (destination.mode()) {
            case CURRENT -> player.getWorld();
            case FIXED -> server.getWorld(destination.fixedWorldId().orElseThrow());
            case OVERWORLD -> chooseTargetWorld(player, TrackingWorldKind.OVERWORLD);
            case NETHER -> chooseTargetWorld(player, TrackingWorldKind.NETHER);
            case END -> chooseTargetWorld(player, TrackingWorldKind.END);
        };
        return world == null ? null : searchOrigin(player, world);
    }
    void extensionSelection(UUID player, TrackingTargetId target) {
        deferredNativeRefresh.cancel(player);forcedNativeRefresh.remove(player);
        if (state != null) state.setRunnerSelection(player, target);
        invalidateStructureSearch(player); lastDisplays.remove(player);
    }
    void extensionRefreshRequested(UUID player) {
        if(extensions!=null)extensions.effectiveTarget(player).ifPresent(target->{
            if(!extensions.registry.customLocator(target))extensionInvalidateNative(new com.caxture.manhuntuniversal.api.tracking.TrackingInvalidation(Optional.of(target),Optional.of(player),false));
        });
    }
    void extensionInvalidateNative(com.caxture.manhuntuniversal.api.tracking.TrackingInvalidation scope) {
        if (state == null) return;
        TrackingTargetId target = scope.targetId().map(ExtendedTrackingController::nativeTarget).orElse(TrackingTargetId.NONE);
        if (scope.targetId().isPresent() && target == TrackingTargetId.NONE) return;
        StaticSearchState specific = scope.playerId().map(staticSearches::get).orElse(null);
        Player recipient = scope.playerId().map(this::onlinePlayer).orElse(null);
        // With no active search there may still be a completed exact-input cache entry.
        // Bound this invalidation to the recipient's current target world, rather than silently doing nothing.
        World currentWorld = recipient == null ? null : target == TrackingTargetId.NONE ? recipient.getWorld()
                : chooseTargetWorld(recipient, target.targetWorldKind().orElseThrow());
        UUID world = specific != null && (target == TrackingTargetId.NONE || specific.target() == target)
                ? specific.worldId() : currentWorld == null ? null : currentWorld.getUID();
        java.util.function.BiPredicate<UUID, TrackingTargetId> matches = (worldId, kind) ->
                (target == TrackingTargetId.NONE || kind == target)
                && (scope.playerId().isEmpty() || world != null && world.equals(worldId));
        for (var entry : List.copyOf(staticSearches.entrySet())) {
            StaticSearchState search = entry.getValue();
            if (!matches.test(search.worldId(), search.target())) continue;
            UUID player = entry.getKey();
            state.invalidate(player);
            sharedStructures.cancel(player);
            staticSearches.put(player, new StaticSearchState(search.target(), search.worldId(), search.origin(),
                    search.result(), search.searchedAt(), false, search.token()));
            deferredNativeRefresh.request(player, search.searchedAt().plusSeconds(extensionSettings().retargetCooldownSeconds()));
        }
        extensions.locating.invalidate(q -> !q.targetId().equals(LocationQuery.NETHER_PORTAL)
                && matches.test(q.origin().worldId(), ExtendedTrackingController.nativeTarget(q.targetId())));
        sharedStructures.invalidateMatching(key -> matches.test(key.worldId(), key.target()));
        nearbyStructures.invalidate(matches);
        if (scope.playerId().isPresent() && specific == null)
            deferredNativeRefresh.request(scope.playerId().get(), Instant.now(clock));
    }
    Location extensionMovementReference(Player player,World world){return movementReference(player,world);}
    void extensionRefreshNow() { runningSession().ifPresent(this::tick); }
    void extensionDisplayNow() { runningSession().ifPresent(this::refreshDistanceDisplays); }
    void extensionProjectionInvalidated(UUID player) { lastDisplays.remove(player); }
    private TrackingDisplay overrideDisplay(Player player,Instant now,boolean allowSearch) {
        UUID id=player.getUniqueId();
        if (extensions.selectable(id) && extensions.effectiveTarget(id).isEmpty())
            return status("tracking.actionbar.runner-select-target");
        if(extensions.disabled(id))return new TrackingDisplay("tracking.actionbar.disabled",Map.of(),null,player.getWorld());
        if(extensions.playerOverride(id)) {
            var target=extensions.playerTarget(id).orElse(null);Location destination=null;
            if(target!=null){var value=target.position();World world=server.getWorld(value.worldId());if(world!=null)destination=new Location(world,value.x(),value.y(),value.z());}
            return locatedDisplay(player,target==null?"?":target.name(),destination,target==null?null:server.getWorld(target.position().worldId()),false,allowSearch);
        }
        if(allowSearch)extensions.maintain(player);
        TrackingTargetId desired=state.runnerSelection(id);
        if(allowSearch){TrackingTargetId previous=desiredTargets.put(id,desired);if(previous!=desired){invalidateStructureSearch(id);desiredTargets.put(id,desired);}}
        return extensions.handles(id)?extendedDisplay(player,allowSearch):desired==TrackingTargetId.NONE
                ?new TrackingDisplay("tracking.actionbar.not-found",Map.of("target","?","dimension",dimensionName(player,null)),null,player.getWorld())
                :staticDisplay(player,desired,now,allowSearch);
    }
    private TrackingDisplay extendedDisplay(Player player, boolean allowSearch) {
        String id = extensions.effectiveTarget(player.getUniqueId()).orElse("");
        String name = extensions.name(player.getUniqueId(), id);
        var result = extensions.result(player.getUniqueId()).orElse(null);
        Location destination = result == null ? null : result.position().map(value -> {
            World world = server.getWorld(value.worldId()); return world == null ? null : new Location(world, value.x(), value.y(), value.z());
        }).orElse(null);
        World targetWorld = destination == null ? extensions.registry.definition(id).map(definition -> extensionOrigin(player, definition.world()))
                .map(Location::getWorld).orElse(null) : destination.getWorld();
        return locatedDisplay(player,name,destination,targetWorld,result==null,allowSearch);
    }
    private TrackingDisplay locatedDisplay(Player player,String name,Location destination,World targetWorld,boolean searching,boolean allowSearch) {
        Map<String, String> placeholders = Map.of("target", name, "dimension", dimensionName(player, targetWorld));
        if (searching) return new TrackingDisplay("tracking.actionbar.searching", placeholders, null, targetWorld);
        if (destination == null) return new TrackingDisplay("tracking.actionbar.not-found", placeholders, null, targetWorld);
        if (destination.getWorld().equals(player.getWorld())) return new TrackingDisplay("tracking.actionbar.same-dimension", Map.of(
                "target", name, "dimension", dimensionName(player, targetWorld), "distance", Long.toString(TrackingPolicy.roundedDisplayDistance(position(player.getLocation()), position(destination))),
                "unit", languages.text(player, "unit.blocks")), destination, null);
        PortalSearchState portal = allowSearch ? ensurePortalSearch(player, Instant.now(clock)) : portalSearches.get(player.getUniqueId());
        if (portal != null && portal.result() != null) return new TrackingDisplay("tracking.actionbar.cross-dimension", placeholders, portal.result(), null);
        return new TrackingDisplay(portal != null && portal.searching() ? "tracking.actionbar.searching-portal" : "tracking.actionbar.no-portal", placeholders, null, player.getWorld());
    }
    Optional<com.caxture.manhuntuniversal.api.tracking.TrackingSnapshot> extensionSnapshot(UUID playerId, Optional<String> selection) {
        Player player = onlinePlayer(playerId); if (player == null || state == null) return Optional.empty();
        com.caxture.manhuntuniversal.api.tracking.TrackingStatus status = com.caxture.manhuntuniversal.api.tracking.TrackingStatus.IDLE;
        GameSession session = runningSession().orElse(null);
        boolean forced=extensions!=null&&extensions.overridden(playerId);
        if ((selection.isPresent()||forced) && (session == null || session.isEliminatedParticipant(playerId) || pendingPlayers.needsReset(playerId)
                || (!forced&&(!session.isRunnerAlive(playerId)||!configuration.get(BooleanConfigKey.RUNNER_COMPASS_ENABLED))) || coreUseDenied.contains(playerId)
                || forced&&extensions.disabled(playerId))) {
            return Optional.of(new com.caxture.manhuntuniversal.api.tracking.TrackingSnapshot(playerId, selection,
                    com.caxture.manhuntuniversal.api.tracking.TrackingStatus.DISABLED, Optional.empty(), Optional.empty(),
                    java.util.OptionalDouble.empty(), "", "Tracking is unavailable for this player", extensions == null ? 0 : extensions.registry.revision()));
        }
        Location destination = null; String source = "", detail = "";
        if(extensions!=null&&extensions.playerOverride(playerId)) {
            var target=extensions.playerTarget(playerId).orElse(null);
            selection=target==null?Optional.empty():Optional.of("player:"+target.playerId());
            if(target!=null){var value=target.position();World world=server.getWorld(value.worldId());if(world!=null)destination=new Location(world,value.x(),value.y(),value.z());}
            status=destination==null?com.caxture.manhuntuniversal.api.tracking.TrackingStatus.NOT_FOUND:com.caxture.manhuntuniversal.api.tracking.TrackingStatus.FOUND;
            source="core:player";
        } else if (extensions != null && extensions.handles(playerId)) {
            var result = extensions.result(playerId).orElse(null);
            status = result == null ? com.caxture.manhuntuniversal.api.tracking.TrackingStatus.SEARCHING : switch (result.status()) {
                case FOUND -> com.caxture.manhuntuniversal.api.tracking.TrackingStatus.FOUND;
                case FAILED -> com.caxture.manhuntuniversal.api.tracking.TrackingStatus.FAILED;
                default -> com.caxture.manhuntuniversal.api.tracking.TrackingStatus.NOT_FOUND;
            };
            if (result != null) { source = result.source(); detail = result.detail(); destination = result.position().map(value -> {
                World world = server.getWorld(value.worldId()); return world == null ? null : new Location(world, value.x(), value.y(), value.z());
            }).orElse(null); }
        } else if (selection.isPresent()) {
            StaticSearchState search = staticSearches.get(playerId); destination = search == null ? null : search.result();
            if (search != null && player.getWorld().getUID().equals(search.worldId())) {
                destination = structureTargets.nearest(search.target(), position(player.getLocation()), destination == null ? null : point(destination), extensionSettings().searchRadiusBlocks())
                        .map(this::location).orElse(destination);
            }
            status = destination != null ? com.caxture.manhuntuniversal.api.tracking.TrackingStatus.FOUND
                    : search == null || search.searching() ? com.caxture.manhuntuniversal.api.tracking.TrackingStatus.SEARCHING : com.caxture.manhuntuniversal.api.tracking.TrackingStatus.NOT_FOUND;
            source = destination != null && structureTargets.confirmedSpawner(destination.getWorld().getUID(), destination.getX(), destination.getY(), destination.getZ())
                    ? "core:blaze-spawner" : "core:structure";
        }
        TrackingDisplay display = lastDisplays.get(playerId);
        Location guidance = destination == null ? null : destination.getWorld().equals(player.getWorld()) ? destination
                : display == null ? null : display.direction();
        Optional<com.caxture.manhuntuniversal.api.WorldPosition> logical = Optional.ofNullable(destination).map(ExtendedTrackingController::point);
        Optional<com.caxture.manhuntuniversal.api.WorldPosition> pointing = Optional.ofNullable(guidance).map(ExtendedTrackingController::point);
        java.util.OptionalDouble distance = guidance != null && guidance.getWorld().equals(player.getWorld())
                ? java.util.OptionalDouble.of(Math.sqrt(player.getLocation().distanceSquared(guidance))) : java.util.OptionalDouble.empty();
        return Optional.of(new com.caxture.manhuntuniversal.api.tracking.TrackingSnapshot(playerId, selection, status, logical, pointing,
                distance, source, detail, extensions == null ? 0 : extensions.registry.revision()));
    }
    public void refreshPresentation(com.caxture.manhuntuniversal.api.paper.presentation.RefreshRequest request) {
        Player player = onlinePlayer(request.playerId()); GameSession session = runningSession().orElse(null);
        if (player == null || session == null || state == null) return;
        var scope = com.caxture.manhuntuniversal.api.paper.presentation.RefreshScope.class;
        if (request.scopes().contains(com.caxture.manhuntuniversal.api.paper.presentation.RefreshScope.ITEMS)) {
            var kind = expectedKind(session, player.getUniqueId()).orElse(null);
            if (kind != null) for (ItemStack item : player.getInventory().getContents()) if (isCurrentCompass(item, session.id(), kind)) refreshCompassPresentation(item, player, kind);
        }
        if (request.scopes().contains(com.caxture.manhuntuniversal.api.paper.presentation.RefreshScope.TEXT)) refreshDistanceDisplays(session);
        if (extensions != null) {
            if (request.scopes().contains(com.caxture.manhuntuniversal.api.paper.presentation.RefreshScope.MENU)) extensions.prepare(List.of(player));
            if (request.scopes().contains(com.caxture.manhuntuniversal.api.paper.presentation.RefreshScope.LOCATING)) extensions.refresh(player.getUniqueId());
        }
    }

    private record TrackingDisplay(
            String messageKey,
            Map<String, String> placeholders,
            Location direction,
            World invalidDirectionWorld
    ) {
    }

    private record StaticSearchState(
            TrackingTargetId target,
            UUID worldId,
            Location origin,
            Location result,
            Instant searchedAt,
            boolean searching,
            TrackingSearchToken token
    ) {
    }

    private record PortalSearchState(
            UUID worldId,
            Location origin,
            Location result,
            Instant searchedAt,
            boolean searching,
            long version
    ) {
    }

    private record StructureSearchKey(UUID worldId, TrackingTargetId target,
                                      double x, double y, double z, int radiusChunks) {}

    private static final class VillageAccumulator {
        private final SharedSearchCache<StructureSearchKey, PortalPoint>.Work work;
        private final Location origin;
        private int remaining = VILLAGES.size();
        private Location best;

        private VillageAccumulator(SharedSearchCache<StructureSearchKey, PortalPoint>.Work work, Location origin) {
            this.work = work;
            this.origin = origin;
        }

        SharedSearchCache<StructureSearchKey, PortalPoint>.Work work() {
            return work;
        }

        Location origin() {
            return origin;
        }

        int remaining() {
            return remaining;
        }

        Location best() {
            return best;
        }

        void best(Location value) {
            best = value;
        }

        void completeOne() {
            remaining--;
        }
    }
}
