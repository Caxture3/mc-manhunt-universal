package com.caxture.manhuntuniversal.runtime;

import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.config.TrackingSettings;
import com.caxture.manhuntuniversal.game.CountdownSequence;
import com.caxture.manhuntuniversal.game.CountdownStep;
import com.caxture.manhuntuniversal.game.EndDragonPresenceProbe;
import com.caxture.manhuntuniversal.game.GameManager;
import com.caxture.manhuntuniversal.game.GameResult;
import com.caxture.manhuntuniversal.game.GameSession;
import com.caxture.manhuntuniversal.game.SessionState;
import com.caxture.manhuntuniversal.game.TerminationReason;
import com.caxture.manhuntuniversal.game.TrackingSettingsSnapshot;
import com.caxture.manhuntuniversal.game.GameWinner;
import com.caxture.manhuntuniversal.extension.GameExtensionHooks;
import com.caxture.manhuntuniversal.player.CountdownBlindnessService;
import com.caxture.manhuntuniversal.player.PendingPlayerState;
import com.caxture.manhuntuniversal.player.PlayerResetService;
import com.caxture.manhuntuniversal.player.RunnerSpectatorService;
import com.caxture.manhuntuniversal.presentation.IdentityDisplayService;
import com.caxture.manhuntuniversal.presentation.MatchPresentation;
import com.caxture.manhuntuniversal.tracking.CompassTrackingService;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.boss.DragonBattle;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import com.caxture.manhuntuniversal.api.locating.PortalPassage;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public final class ActiveGameCoordinator {
    private final JavaPlugin plugin;
    private final Server server;
    private final GameManager gameManager;
    private final ConfigurationService configuration;
    private final PendingPlayerState pendingPlayers;
    private final CountdownBlindnessService blindness;
    private final PlayerResetService playerReset;
    private final IdentityDisplayService identity;
    private final MatchPresentation presentation;
    private final CompassTrackingService tracking;
    private final Clock clock;
    private final com.caxture.manhuntuniversal.player.PlayerStartService starts;
    private final com.caxture.manhuntuniversal.player.HunterStartWaitService hunterWait;
    public com.caxture.manhuntuniversal.player.PlayerStartService starts(){return starts;}

    private BukkitTask countdownTask;
    private BukkitTask dragonPresenceTask;
    private final PendingResetRetrier pendingResetRetrier;
    private final RunnerSpectatorService spectators;
    private UUID countdownSessionId;
    private int countdownRemaining;
    private GameExtensionHooks extensionHooks = GameExtensionHooks.NONE;
    private Runnable runningEnvironmentChanged = () -> {}, lobbyReturned = () -> {};
    private java.util.function.Consumer<GameSession> recoveryStarted = game -> {};
    private java.util.function.Consumer<GameSession> recoveryEnded = game -> {};
    private boolean recovering;
    public void recovering(boolean value) { recovering = value; }
    public boolean recovering() { return recovering; }

    public void onRecoveryBoundary(java.util.function.Consumer<GameSession> start,
                                   java.util.function.Consumer<GameSession> end) {
        recoveryStarted = start;
        recoveryEnded = end;
    }

    private Runnable checkpointNeeded = () -> {};
    public void onCheckpointNeeded(Runnable listener) { checkpointNeeded = listener; }
    public void onRunningEnvironmentChanged(Runnable listener) { runningEnvironmentChanged = listener; }
    public void onLobbyReturned(Runnable listener) { lobbyReturned = listener; }

    public void setExtensionHooks(GameExtensionHooks hooks) {
        extensionHooks = java.util.Objects.requireNonNull(hooks);
    }

    public GameExtensionHooks extensionHooks() { return extensionHooks; }

    public ActiveGameCoordinator(
            JavaPlugin plugin,
            GameManager gameManager,
            ConfigurationService configuration,
            PendingPlayerState pendingPlayers,
            CountdownBlindnessService blindness,
            PlayerResetService playerReset,
            IdentityDisplayService identity,
            MatchPresentation presentation,
            CompassTrackingService tracking,
            Clock clock
    ) {
        this.plugin = plugin;
        this.server = plugin.getServer();
        this.gameManager = gameManager;
        this.configuration = configuration;
        this.pendingPlayers = pendingPlayers;
        this.blindness = blindness;
        this.playerReset = playerReset;
        this.identity = identity;
        this.presentation = presentation;
        this.tracking = tracking;
        this.clock = clock;
        this.starts = new com.caxture.manhuntuniversal.player.PlayerStartService(server);
        this.hunterWait = new com.caxture.manhuntuniversal.player.HunterStartWaitService(plugin,gameManager,starts,pendingPlayers,blindness,presentation,clock,
                ()->runningSession().ifPresent(tracking::tick),this::stopAdmin);
        tracking.startupHeld(hunterWait::held);
        this.spectators = new RunnerSpectatorService(server, gameManager,
                action -> server.getScheduler().runTask(plugin, () ->
                        extensionHooks.inMutation(() -> { action.run(); return null; })));
        this.pendingResetRetrier = new PendingResetRetrier(action -> {
            BukkitTask task = server.getScheduler().runTaskTimer(plugin, action, 1L, 20L);
            return task::cancel;
        });
    }

    public void beginCountdown(GameSession session, int seconds, Runnable activation) {
        cancelCountdownTask();
        CountdownSequence sequence = new CountdownSequence(seconds);
        countdownSessionId = session.id();
        countdownRemaining = seconds;
        countdownTask = new BukkitRunnable() {
            @Override
            public void run() {
                GameSession current = currentSession(session.id()).orElse(null);
                if (current == null || current.state() != SessionState.COUNTDOWN) {
                    cancelCountdownTask();
                    return;
                }
                CountdownStep step = sequence.next();
                if (step instanceof CountdownStep.Number number) {
                    countdownRemaining = number.value();
                    current.participants().forEach(participant -> {
                        Player player = server.getPlayer(participant.id());
                        if (player != null && player.isOnline()) {
                            blindness.apply(player);
                        }
                    });
                    presentation.showCountdown(current, number.value());
                } else if (step == CountdownStep.Start.INSTANCE) {
                    cancelCountdownTask();
                    activation.run();
                } else {
                    cancelCountdownTask();
                }
            }
        }.runTaskTimer(plugin, 0L, 20L);
    }

    public boolean activate(GameSession session) {
        return extensionHooks.inMutation(() -> activateInternal(session));
    }

    private boolean activateInternal(GameSession session) {
        TrackingSettings trackingSettings = configuration.matchValues().trackingSettings();
        GameSession activated = gameManager.activate(
                session.id(), Instant.now(clock),
                new TrackingSettingsSnapshot(
                        trackingSettings.retargetDistanceBlocks(),
                        trackingSettings.retargetCooldownSeconds(),
                        trackingSettings.searchRadiusBlocks())).orElse(null);
        if (activated == null) {
            return false;
        }
        identity.begin(activated);
        try{hunterWait.start();}catch(RuntimeException|LinkageError error){plugin.getLogger().log(java.util.logging.Level.SEVERE,"Cannot initialize hunter waiting state",error);cancel(activated.id(),TerminationReason.START_CANCELLED,false);return false;}
        recoveryStarted.accept(activated);
        tracking.start(activated);
        presentation.showStart(activated);
        extensionHooks.started(activated);
        runningEnvironmentChanged.run();
        // With player reset disabled, a runner may already be in the End at activation.
        activated.livingRunnerIds().forEach(playerId -> {
            Player player = server.getPlayer(playerId);
            if (player != null && player.isOnline() && player.getWorld().getEnvironment() == World.Environment.THE_END) {
                playerChangedWorld(player);
            }
        });
        return true;
    }

    public int countdownRemaining(UUID sessionId) {
        return sessionId.equals(countdownSessionId) ? countdownRemaining : 0;
    }

    public boolean stopAdmin() {
        return extensionHooks.inMutation(this::stopAdminInternal);
    }

    private boolean stopAdminInternal() {
        GameSession session = gameManager.activeSession().orElse(null);
        if (session == null) {
            return false;
        }
        return cancel(session.id(), TerminationReason.ADMIN_STOPPED, true);
    }

    public void disable() {
        extensionHooks.inMutation(() -> { disableInternal(); return null; });
    }

    private void disableInternal() {
        gameManager.activeSession().ifPresent(session ->
                cancel(session.id(), TerminationReason.PLUGIN_DISABLED, true));
        cancelAllTasks();
        blindness.restoreAllOnline();
        tracking.shutdown();
        spectators.restoreAllOnline();
        gameManager.teamSelections().clear();
    }
    public java.util.Map<UUID,RunnerSpectatorService.OriginalMode> spectatorSnapshot() { return spectators.snapshot(); }
    public void restoreSpectators(java.util.Map<UUID,RunnerSpectatorService.OriginalMode> saved) { spectators.restoreSnapshot(saved); }
    public void suspendForRestart() {
        suspendRecovery();
        gameManager.teamSelections().clear();
    }

    public void suspendRecovery() {
        for(Runnable action:java.util.List.<Runnable>of(this::cancelAllTasks,blindness::restoreAllOnline,tracking::shutdown,
                ()->gameManager.activeSession().ifPresent(identity::clear),spectators::restoreAllOnline)) {
            try {action.run();}catch(RuntimeException|LinkageError error){plugin.getLogger().log(java.util.logging.Level.SEVERE,"Restart suspension cleanup failed",error);}
        }
    }
    public void resumeRunning(GameSession session,java.util.Map<UUID,java.util.List<com.caxture.manhuntuniversal.tracking.TrackingPosition>> positions,java.util.Map<UUID,String> selections, java.util.Map<UUID,java.util.List<PortalPassage>> passages) {
        extensionHooks.inMutation(()->{resumeRunningInternal(session,positions,selections,passages);return null;});
    }
    private void resumeRunningInternal(GameSession session,java.util.Map<UUID,java.util.List<com.caxture.manhuntuniversal.tracking.TrackingPosition>> positions,java.util.Map<UUID,String> selections, java.util.Map<UUID,java.util.List<PortalPassage>> passages) {
        requireRunningSession(session);
        server.getOnlinePlayers().forEach(identity::restorePending);
        identity.begin(session);
        hunterWait.start();
        tracking.resume(session,positions,selections,passages);
        server.getOnlinePlayers().forEach(this::playerJoined);
        session.targetEndWorldId().ifPresent(world->startDragonPresenceProbe(session.id(),world));
        runningEnvironmentChanged.run();
    }

    public void abortStart(UUID expectedSessionId) {
        cancel(expectedSessionId, TerminationReason.START_CANCELLED, false);
    }

    public void playerDied(Player player) {
        extensionHooks.inMutation(() -> {
            GameSession session = runningSession().orElse(null);
            if (session != null) eliminateInMatch(session, player.getUniqueId(),
                    Optional.ofNullable(player.getKiller()).map(Player::getUniqueId), "DEATH");
            return null;
        });
    }

    public boolean eliminateForApi(UUID sessionId, UUID playerId) {
        return extensionHooks.inMutation(() -> {
            GameSession session = currentSession(sessionId).filter(s -> s.state() == SessionState.RUNNING).orElse(null);
            return session != null && eliminateInMatch(session, playerId, Optional.empty(), "API");
        });
    }

    private boolean eliminateInMatch(GameSession session, UUID playerId, Optional<UUID> killer, String cause) {
        if (session.participant(playerId).isEmpty() || session.isEliminatedParticipant(playerId)) return false;
        long revision = session.revision();
        if (!extensionHooks.shouldEliminate(session, playerId, cause)
                || currentSession(session.id()).orElse(null) != session || session.state() != SessionState.RUNNING
                || session.revision() != revision) return false;
        Optional<GameResult> result = gameManager.eliminateParticipant(session.id(), playerId, killer, Instant.now(clock));
        if (!session.isEliminatedParticipant(playerId)) return false;
        // A synchronous listener may have stopped this game during the finishing check.
        if (currentSession(session.id()).orElse(null) != session) return true;
        pendingResetRetrier.cancel(playerId);
        pendingPlayers.completeReset(playerId);
        hunterWait.release(playerId,true);
        Player player = server.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            spectators.eliminated(session, player);
            tracking.runnerEliminated(player);
        }
        extensionHooks.eliminated(session, playerId, cause);
        result.ifPresent(this::finish);
        return true;
    }

    public boolean reviveForApi(UUID sessionId, UUID playerId) {
        return extensionHooks.inMutation(() -> {
            GameSession session = currentSession(sessionId).filter(s -> s.state() == SessionState.RUNNING).orElse(null);
            if (session == null || !gameManager.reviveParticipant(sessionId, playerId)) return false;
            spectators.revived(playerId);
            Player player = server.getPlayer(playerId);
            if (player != null && player.isOnline()) {
                Runnable refresh = () -> {
                    if (currentSession(sessionId).orElse(null) != session || session.state() != SessionState.RUNNING
                            || session.isEliminatedParticipant(playerId) || !player.isOnline() || player.isDead()) return;
                    extensionHooks.inMutation(() -> {
                        tracking.playerJoined(player, session);
                        detectTargetEnd(player);
                        return null;
                    });
                };
                if (player.isDead()) server.getScheduler().runTask(plugin, refresh); else refresh.run();
            }
            extensionHooks.revived(session, playerId);
            return true;
        });
    }

    public boolean finishForApi(UUID sessionId, GameWinner winner, String reason) {
        return extensionHooks.inMutation(() -> {
            Optional<GameResult> result = gameManager.finishCustom(sessionId, winner, reason, Instant.now(clock));
            result.ifPresent(this::finish);
            return result.isPresent();
        });
    }

    public boolean playerAvailableForRoleChange(UUID playerId) {
        return RoleChangeAvailability.available(server, pendingPlayers, playerId);
    }

    public void rolesChanged(GameSession session) {
        requireRunningSession(session);
        hunterWait.sync();
        var knownPositions=tracking.positionSnapshot();
        var passages=tracking.passageSnapshot();
        // Revoke every old UI capability, search token and bound compass before issuing new roles.
        tracking.finish(session);
        requireRunningSession(session);
        identity.clear(session);
        requireRunningSession(session);
        identity.begin(session);
        requireRunningSession(session);
        tracking.resume(session,knownPositions,java.util.Map.of(),passages);
        requireRunningSession(session);
        presentation.showRolesChanged(session);
        // A newly assigned runner may already be in the End.
        session.livingRunnerIds().forEach(id -> {
            Player player = server.getPlayer(id);
            if (player != null && player.isOnline()) detectTargetEnd(player);
        });
    }
    public void revealCurrentRoles(GameSession session) {
        requireRunningSession(session);
        presentation.showRolesChanged(session);
    }

    private void requireRunningSession(GameSession session) {
        if (currentSession(session.id()).orElse(null) != session || session.state() != SessionState.RUNNING) {
            throw new IllegalStateException("Match changed during role synchronization");
        }
    }

    public void playerRespawned(Player player) {
        spectators.respawned(player);
    }

    public void playerChangedWorld(Player player) {
        extensionHooks.inMutation(() -> {
            tracking.playerChangedWorld(player, null);
            detectTargetEnd(player);
            return null;
        });
    }

    private void detectTargetEnd(Player player) {
        if (player.getWorld().getEnvironment() != World.Environment.THE_END) {
            return;
        }
        GameSession session = runningSession().orElse(null);
        if (session != null && gameManager.bindTargetEnd(
                session.id(), player.getUniqueId(), player.getWorld().getUID())) {
            startDragonPresenceProbe(session.id(), player.getWorld().getUID());
            extensionHooks.endEntered(session, player.getUniqueId(), player.getWorld().getUID());
        }
    }

    public void enderDragonDied(UUID worldId) {
        extensionHooks.inMutation(() -> { enderDragonDiedInternal(worldId); return null; });
    }

    private void enderDragonDiedInternal(UUID worldId) {
        GameSession session = runningSession().orElse(null);
        if (session != null) {
            gameManager.recordEnderDragonDeath(
                    session.id(), worldId, Instant.now(clock)).ifPresent(this::finish);
        }
    }

    public void playerJoined(Player player) {
        identity.restorePending(player);
        spectators.joined(player);
        tracking.cleanupStale(player);
        GameSession session = gameManager.activeSession().orElse(null);
        if (session == null) {
            blindness.restore(player);
            return;
        }
        boolean participant = session.participant(player.getUniqueId()).isPresent();
        if (!participant) {
            blindness.restore(player);
            return;
        }
        if (session.state() == SessionState.COUNTDOWN) {
            blindness.apply(player);
            return;
        }
        if (session.state() != SessionState.RUNNING) {
            blindness.restore(player);
            return;
        }
        if (session.isEliminatedParticipant(player.getUniqueId())) {
            blindness.restore(player);
            identity.applyJoiningPlayer(session, player);
            return;
        }
        if (pendingPlayers.needsReset(player.getUniqueId())) {
            if (!tryCompletePendingReset(session, player)) {
                schedulePendingResetRetry(session.id(), player.getUniqueId());
            }
            return;
        }
        blindness.restore(player);
        identity.applyJoiningPlayer(session, player);
        hunterWait.joined(player);
        tracking.playerJoined(player, session);
        if (session.isRunnerAlive(player.getUniqueId()) && player.getWorld().getEnvironment() == World.Environment.THE_END) {
            playerChangedWorld(player);
        }
    }

    public void playerQuit(Player player) {
        gameManager.teamSelections().remove(player.getUniqueId());
        pendingResetRetrier.cancel(player.getUniqueId());
        tracking.playerQuit(player);
        // UUID-backed reset and restoration debt intentionally survives the disconnect.
    }

    public void portalArrived(Player player, UUID source) {
        tracking.portalArrived(player, source);
    }

    public void playerTeleported(Player player, org.bukkit.Location from, org.bukkit.Location to, boolean portal) {
        tracking.playerTeleported(player, from, to, portal);
    }

    public void configurationChanged(BooleanConfigKey key) {
        if (key == BooleanConfigKey.DISABLE_PIGLIN_BRUTES) runningEnvironmentChanged.run();
        if (key == BooleanConfigKey.FORCE_RANDOM_ROLES) {
            gameManager.teamSelections().setForcedRandom(configuration.get(key));
        } else if (key == BooleanConfigKey.HIDE_ROLE_ASSIGNMENTS) {
            boolean hidden = configuration.get(key);
            identity.setHidden(hidden);
            if (!hidden && gameManager.activeSession().filter(s -> s.state() != SessionState.COUNTDOWN).isEmpty()) {
                gameManager.teamSelections().snapshot().forEach(identity::updateLobbyChoice);
            }
        }
        tracking.configurationChanged(key);
    }

    private void startDragonPresenceProbe(UUID sessionId, UUID worldId) {
        cancelDragonPresenceTask();
        EndDragonPresenceProbe probe = new EndDragonPresenceProbe();
        dragonPresenceTask = new BukkitRunnable() {
            @Override
            public void run() {
                GameSession session = currentSession(sessionId).orElse(null);
                if (session == null || session.state() != SessionState.RUNNING
                        || session.targetEndWorldId().filter(worldId::equals).isEmpty()) {
                    cancelDragonPresenceTask();
                    return;
                }
                World world = server.getWorld(worldId);
                if (world == null) return;
                boolean livingDragon = world != null && world.getEntitiesByClass(EnderDragon.class).stream()
                        .anyMatch(dragon -> dragon.isValid() && !dragon.isDead());
                DragonBattle battle = world == null ? null : world.getEnderDragonBattle();
                boolean respawnInProgress = battle != null
                        && battle.getRespawnPhase() != DragonBattle.RespawnPhase.NONE;
                EndDragonPresenceProbe.Outcome outcome = probe.observe(livingDragon, respawnInProgress);
                if (outcome == EndDragonPresenceProbe.Outcome.WAITING) {
                    return;
                }
                cancelDragonPresenceTask();
                if (outcome == EndDragonPresenceProbe.Outcome.ABSENT) {
                    extensionHooks.inMutation(() -> {
                        gameManager.recordEnderDragonAbsent(sessionId, worldId, Instant.now(clock))
                                .ifPresent(ActiveGameCoordinator.this::finish);
                        return null;
                    });
                }
            }
        }.runTaskTimer(plugin, 1L, 1L);
    }

    private boolean tryCompletePendingReset(GameSession session, Player player) {
        org.bukkit.Location destination;
        try{destination=starts.target(player.getUniqueId());}catch(IllegalArgumentException error){return false;}
        if (!player.teleport(
                destination,
                PlayerTeleportEvent.TeleportCause.PLUGIN)) {
            return false;
        }
        playerReset.reset(player);
        if(session.roleOf(player.getUniqueId()).orElseThrow()==com.caxture.manhuntuniversal.game.Role.HUNTER)starts.anchor(player.getUniqueId(),player.getLocation());
        pendingPlayers.completeReset(player.getUniqueId());
        blindness.discard(player.getUniqueId());
        identity.applyJoiningPlayer(session, player);
        hunterWait.joined(player);
        tracking.playerJoined(player, session);
        return true;
    }

    private void schedulePendingResetRetry(UUID sessionId, UUID playerId) {
        pendingResetRetrier.start(playerId, () -> {
            GameSession session = currentSession(sessionId)
                    .filter(current -> current.state() == SessionState.RUNNING)
                    .filter(current -> current.participant(playerId).isPresent())
                    .orElse(null);
            Player player = server.getPlayer(playerId);
            if (session == null || player == null || !player.isOnline()
                    || !pendingPlayers.needsReset(playerId)) {
                return PendingResetRetrier.Outcome.CANCEL;
            }
            return tryCompletePendingReset(session, player)
                    ? PendingResetRetrier.Outcome.COMPLETE : PendingResetRetrier.Outcome.RETRY;
        });
    }

    private boolean cancel(UUID expectedSessionId, TerminationReason reason, boolean announce) {
        GameSession session = gameManager.cancel(
                expectedSessionId, reason, Instant.now(clock)).orElse(null);
        if (session == null) {
            return false;
        }
        try {
            if (announce) {
                presentation.showStopped(reason);
            }
        } finally {
            try {
                cleanup(session);
            } finally {
                extensionHooks.ended(session, reason, null);
            }
        }
        return true;
    }

    private void finish(GameResult result) {
        GameSession session = currentSession(result.sessionId()).orElse(null);
        if (session == null) {
            return;
        }
        try {
            presentation.showResult(result);
        } finally {
            try {
                cleanup(session);
            } finally {
                extensionHooks.ended(session, result.reason() == com.caxture.manhuntuniversal.game.GameResultReason.CUSTOM
                        ? TerminationReason.EXTENSION_FINISHED : switch (result.reason()) {
                            case RUNNER_DIED -> TerminationReason.RUNNER_DIED;
                            case ENDER_DRAGON_DEFEATED -> TerminationReason.ENDER_DRAGON_DEFEATED;
                            case ENDER_DRAGON_ABSENT -> TerminationReason.ENDER_DRAGON_ABSENT;
                            case CUSTOM -> TerminationReason.EXTENSION_FINISHED;
                        }, result);
            }
        }
    }

    private void cleanup(GameSession session) {
        recoveryEnded.accept(session);
        // Every subsystem must get its cleanup attempt even when another plugin breaks a platform operation.
        for (Runnable action : java.util.List.<Runnable>of(
                this::cancelAllTasks, blindness::restoreAllOnline,
                ()->hunterWait.stop(true),
                starts::clear,
                () -> tracking.finish(session), () -> identity.clear(session),
                () -> spectators.finish(session.id()),
                () -> session.participants().forEach(participant -> pendingPlayers.completeReset(participant.id())))) {
            try { action.run(); }
            catch (RuntimeException | LinkageError failure) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE, "Match cleanup operation failed", failure);
            }
        }
        gameManager.clearSettled(session.id());
        try {lobbyReturned.run();}finally{checkpointNeeded.run();}
    }

    private Optional<GameSession> currentSession(UUID expectedSessionId) {
        return gameManager.activeSession().filter(session -> session.id().equals(expectedSessionId));
    }

    private Optional<GameSession> runningSession() {
        return gameManager.activeSession().filter(session -> session.state() == SessionState.RUNNING);
    }

    private void cancelAllTasks() {
        hunterWait.stop(false);
        cancelCountdownTask();
        cancelDragonPresenceTask();
        pendingResetRetrier.cancelAll();
    }

    private void cancelCountdownTask() {
        if (countdownTask != null) {
            countdownTask.cancel();
            countdownTask = null;
        }
        countdownSessionId = null;
        countdownRemaining = 0;
    }

    private void cancelDragonPresenceTask() {
        if (dragonPresenceTask != null) {
            dragonPresenceTask.cancel();
            dragonPresenceTask = null;
        }
    }

}
