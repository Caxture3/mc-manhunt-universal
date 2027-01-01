package com.caxture.manhuntuniversal;

import com.caxture.manhuntuniversal.command.MhuCommand;
import com.caxture.manhuntuniversal.command.TeamSelectionPresenter;
import com.caxture.manhuntuniversal.client.LocatorBarController;
import com.caxture.manhuntuniversal.client.PaperTrackingClientPublisher;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.game.GameManager;
import com.caxture.manhuntuniversal.game.RoleAssigner;
import com.caxture.manhuntuniversal.game.TeamPreference;
import com.caxture.manhuntuniversal.i18n.LanguageService;
import com.caxture.manhuntuniversal.listener.BlazeSpawnerProtectionListener;
import com.caxture.manhuntuniversal.listener.NetherPortalProtectionListener;
import com.caxture.manhuntuniversal.listener.GameEventListener;
import com.caxture.manhuntuniversal.optimization.HunterEndAccessListener;
import com.caxture.manhuntuniversal.optimization.EndCombatListener;
import com.caxture.manhuntuniversal.optimization.OreFortuneListener;
import com.caxture.manhuntuniversal.optimization.BlazeRodLootingListener;
import com.caxture.manhuntuniversal.optimization.PiglinBarterListener;
import com.caxture.manhuntuniversal.optimization.PiglinBruteSuppressionListener;
import com.caxture.manhuntuniversal.extension.PaperExtensionService;
import com.caxture.manhuntuniversal.api.ManhuntUniversalApi;
import com.caxture.manhuntuniversal.api.paper.PaperManhuntUniversalApi;
import com.caxture.manhuntuniversal.player.CountdownBlindnessService;
import com.caxture.manhuntuniversal.player.PendingPlayerState;
import com.caxture.manhuntuniversal.player.PlayerResetService;
import com.caxture.manhuntuniversal.presentation.IdentityDisplayService;
import com.caxture.manhuntuniversal.presentation.MatchPresentation;
import com.caxture.manhuntuniversal.presentation.VanillaMatchPresentation;
import com.caxture.manhuntuniversal.runtime.ActiveGameCoordinator;
import com.caxture.manhuntuniversal.runtime.GameStartCoordinator;
import com.caxture.manhuntuniversal.tracking.CompassTrackingService;
import com.caxture.manhuntuniversal.tracking.FabricAwareTrackingSelectionPresenter;
import com.caxture.manhuntuniversal.tracking.PaperDialogTrackingSelectionPresenter;
import com.caxture.manhuntuniversal.tracking.TrackingCompassListener;
import com.caxture.manhuntuniversal.tracking.PortalTrackingListener;
import com.caxture.manhuntuniversal.tracking.TrackingSelectionTargetMapper;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.ServicePriority;

import java.time.Clock;
import java.util.Objects;
import java.util.Random;

public final class ManhuntUniversalPlugin extends JavaPlugin {
    private ActiveGameCoordinator activeGame;
    private EndCombatListener endCombat;
    private com.caxture.manhuntuniversal.recovery.SpearFixes spearFixes;
    private com.caxture.manhuntuniversal.recovery.RecoveryCoordinator recovery;
    private PaperTrackingClientPublisher clientPublisher;
    private IdentityDisplayService identity;
    private PaperExtensionService extensionApi;
    private com.caxture.manhuntuniversal.persistence.RuntimePersistenceService persistence;

    @Override
    public void onEnable() {
        Clock clock = Clock.systemUTC();
        ConfigurationService configuration = new ConfigurationService(this);
        LanguageService language = new LanguageService(this, configuration::showChatPrefix);
        GameManager gameManager = new GameManager(new RoleAssigner(new Random()));
        gameManager.teamSelections().setForcedRandom(configuration.get(BooleanConfigKey.FORCE_RANDOM_ROLES));
        TeamSelectionPresenter teamPresenter = new TeamSelectionPresenter(language,
                () -> !gameManager.teamSelections().forcedRandom());
        java.util.function.IntConsumer updateRunnerCapacity = capacity -> {
            if (gameManager.activeSession().isPresent()) return;
            gameManager.teamSelections().trimRunners(capacity).forEach(playerId -> {
                var player = getServer().getPlayer(playerId);
                if (player != null && player.isOnline()) language.send(player,
                        configuration.get(BooleanConfigKey.HIDE_ROLE_ASSIGNMENTS)
                                ? "team.capacity-cleared-hidden" : "team.capacity-cleared");
            });
        };
        configuration.onRunnerCountChanged(updateRunnerCapacity);
        PendingPlayerState pendingPlayers = new PendingPlayerState();
        CountdownBlindnessService blindness = new CountdownBlindnessService(getServer(), pendingPlayers);
        PlayerResetService playerReset = new PlayerResetService(getServer());
        identity = new IdentityDisplayService(getServer());
        identity.setHidden(configuration.get(BooleanConfigKey.HIDE_ROLE_ASSIGNMENTS));
        gameManager.teamSelections().onChoiceChanged(playerId -> {
            TeamPreference preference = gameManager.teamSelections().preferenceOf(playerId);
            if (gameManager.activeSession().isEmpty() || preference == TeamPreference.RANDOM) {
                identity.updateLobbyChoice(playerId, preference);
            }
        });
        MatchPresentation presentation = new VanillaMatchPresentation(getServer(), language,
                () -> configuration.get(BooleanConfigKey.HIDE_ROLE_ASSIGNMENTS));
        clientPublisher = new PaperTrackingClientPublisher(this);
        CompassTrackingService tracking = new CompassTrackingService(
                this, gameManager, configuration, language,
                new FabricAwareTrackingSelectionPresenter(
                        clientPublisher,
                        new PaperDialogTrackingSelectionPresenter(language)),
                pendingPlayers, clock);
        clientPublisher.setSelectionHandler((player, choice) ->
                tracking.applyRunnerSelection(
                        player,
                        choice.sessionId(),
                        choice.authorizationId(),
                        TrackingSelectionTargetMapper.fromProtocol(choice.selection())));
        clientPublisher.setCloseHandler((player, close) ->
                tracking.cancelRunnerSelection(player, close.sessionId(), close.authorizationId()));
        configuration.onStructureUnlockTimesChanged(tracking::structureUnlockTimesChanged);
        configuration.onNetherCoordinateScaleChanged(tracking::netherCoordinateScaleChanged);
        getServer().getOnlinePlayers().forEach(tracking::cleanupStale);

        activeGame = new ActiveGameCoordinator(
                this, gameManager, configuration, pendingPlayers, blindness, playerReset,
                identity, presentation, tracking, clock);
        endCombat = new EndCombatListener(this,gameManager,configuration,activeGame::recovering);
        activeGame.onLobbyReturned(() -> {
            endCombat.reconcile();
            updateRunnerCapacity.accept(configuration.get(com.caxture.manhuntuniversal.config.IntConfigKey.RUNNER_COUNT));
            gameManager.teamSelections().snapshot().forEach(identity::updateLobbyChoice);
        });
        var bruteSuppression = new PiglinBruteSuppressionListener(getServer(), gameManager, configuration);
        activeGame.onRunningEnvironmentChanged(() -> {
            endCombat.reconcile();
            bruteSuppression.reconcile();
        });
        getServer().getPluginManager().registerEvents(bruteSuppression, this);
        GameStartCoordinator gameStart = new GameStartCoordinator(
                getServer(), gameManager, configuration, language, pendingPlayers,
                blindness, playerReset, activeGame, tracking, clock);
        extensionApi = new PaperExtensionService(this, gameManager, gameStart, activeGame, clock);
        var configurationRegistry = extensionApi.installConfiguration(configuration, language);
        new LocatorBarController(this, configuration);
        extensionApi.installIdentity(this, identity);
        extensionApi.installTracking(this, tracking, clientPublisher);
        activeGame.setExtensionHooks(extensionApi);
        gameManager.onVictoryDecision(extensionApi::decidingVictory);
        getServer().getPluginManager().registerEvents(extensionApi, this);
        MhuCommand handler = new MhuCommand(
                gameManager, gameStart, activeGame, configuration, configurationRegistry, language, presentation, teamPresenter, clock);
        PluginCommand command = Objects.requireNonNull(getCommand("mhu"), "mhu command is missing");
        // Let the executor perform the permission check so its denial is localized per client.
        command.setPermission(null);
        command.setExecutor(handler);
        command.setTabCompleter(handler);

        getServer().getPluginManager().registerEvents(new GameEventListener(activeGame, gameManager, teamPresenter), this);
        getServer().getPluginManager().registerEvents(new TrackingCompassListener(tracking, activeGame::recovering), this);
        getServer().getPluginManager().registerEvents(new PortalTrackingListener(tracking), this);
        getServer().getPluginManager().registerEvents(new com.caxture.manhuntuniversal.portal.NetherCoordinateScaleListener(
                () -> configuration.get(com.caxture.manhuntuniversal.config.IntConfigKey.NETHER_COORDINATE_SCALE), getServer()::getMaxWorldSize), this);
        getServer().getPluginManager().registerEvents(clientPublisher, this);
        getServer().getPluginManager().registerEvents(
                new BlazeSpawnerProtectionListener(language, gameManager, configuration), this);
        getServer().getPluginManager().registerEvents(
                new NetherPortalProtectionListener(gameManager, configuration, language), this);
        getServer().getPluginManager().registerEvents(new OreFortuneListener(this, gameManager, configuration), this);
        getServer().getPluginManager().registerEvents(new BlazeRodLootingListener(gameManager, configuration), this);
        getServer().getPluginManager().registerEvents(new PiglinBarterListener(gameManager, configuration), this);
        getServer().getPluginManager().registerEvents(new HunterEndAccessListener(gameManager, configuration, language), this);
        persistence=new com.caxture.manhuntuniversal.persistence.RuntimePersistenceService(this,gameManager,activeGame,gameStart,pendingPlayers,identity,tracking,configurationRegistry,clock);
        recovery = new com.caxture.manhuntuniversal.recovery.RecoveryCoordinator(this,gameManager,activeGame,
                configuration,extensionApi,persistence,presentation,language,clock);
        if (!recovery.quarantined()) persistence.initialize();
        endCombat.reconcile();
        handler.recovery(recovery);
        spearFixes = new com.caxture.manhuntuniversal.recovery.SpearFixes(this,configuration);
        configuration.onBooleanChanged(key -> {
            activeGame.configurationChanged(key);
            if (key == BooleanConfigKey.FIX_SPEAR_BUGS) spearFixes.refresh();
            if (key == BooleanConfigKey.ENABLE_RECOVER) recovery.configurationChanged();
        });
        // ServiceRegisterEvent is synchronous: publish only after the saved model is installed.
        getServer().getServicesManager().register(ManhuntUniversalApi.class, extensionApi, this, ServicePriority.Normal);
        getServer().getServicesManager().register(PaperManhuntUniversalApi.class, extensionApi, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        try {
            if (spearFixes != null) spearFixes.close();
            if (endCombat != null) endCombat.close();
            if (recovery != null) recovery.close();
            if (persistence != null) persistence.suspend();
            else if (activeGame != null) activeGame.disable();
        } finally {
            try {
                if (extensionApi != null) extensionApi.shutdown();
                getServer().getServicesManager().unregisterAll(this);
            } finally {
                try {
                    if (identity != null) identity.clearLobbyPreviews();
                } finally {
                    if (clientPublisher != null) clientPublisher.shutdown();
                }
            }
        }
    }
}
