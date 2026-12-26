package com.caxture.manhuntuniversal.command;

import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.config.IntConfigKey;
import com.caxture.manhuntuniversal.extension.config.ConfigurationRegistryService;
import com.caxture.manhuntuniversal.game.GameManager;
import com.caxture.manhuntuniversal.game.GameSession;
import com.caxture.manhuntuniversal.game.TeamPreference;
import com.caxture.manhuntuniversal.game.TeamSelectionService;
import com.caxture.manhuntuniversal.i18n.LanguageService;
import com.caxture.manhuntuniversal.presentation.MatchPresentation;
import com.caxture.manhuntuniversal.recovery.RecoveryCoordinator;
import com.caxture.manhuntuniversal.runtime.ActiveGameCoordinator;
import com.caxture.manhuntuniversal.runtime.GameStartCoordinator;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

public final class MhuCommand implements CommandExecutor, TabCompleter {
    public static final String ADMIN_PERMISSION = "manhuntuniversal.admin";

    private final GameManager gameManager;
    private final GameStartCoordinator gameStart;
    private final ActiveGameCoordinator activeGame;
    private final ConfigurationService configuration;
    private final LanguageService language;
    private final MatchPresentation presentation;
    private final Clock clock;
    private final TeamSelectionPresenter teamPresenter;
    private final DebugCommandHandler debugCommands;
    private final RegistryConfigCommands registryCommands;
    private RecoveryCoordinator recovery;

    public void recovery(RecoveryCoordinator recovery) {
        this.recovery = recovery;
    }

    public MhuCommand(
            GameManager gameManager,
            GameStartCoordinator gameStart,
            ActiveGameCoordinator activeGame,
            ConfigurationService configuration,
            ConfigurationRegistryService registry,
            LanguageService language,
            MatchPresentation presentation,
            TeamSelectionPresenter teamPresenter,
            Clock clock
    ) {
        this.gameManager = gameManager;
        this.gameStart = gameStart;
        this.activeGame = activeGame;
        this.configuration = configuration;
        this.registryCommands = new RegistryConfigCommands(registry, language);
        this.language = language;
        this.presentation = presentation;
        this.clock = clock;
        this.teamPresenter = teamPresenter;
        this.debugCommands=new DebugCommandHandler(gameManager,activeGame::extensionHooks,
                ()->configuration.get(BooleanConfigKey.HIDE_ROLE_ASSIGNMENTS),language);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        boolean readOnly = args.length == 0 || args[0].equalsIgnoreCase("status")
                || args[0].equalsIgnoreCase("config") && args.length <= 2;
        if (!readOnly && activeGame.extensionHooks().mutationActive()) {
            language.send(sender, "command.busy");
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("join")) {
            join(sender, args);
            return true;
        }
        if (!CommandAccessPolicy.adminAllowed(sender.hasPermission(ADMIN_PERMISSION))) {
            language.send(sender, "command.no-permission");
            return true;
        }
        if (args.length == 0) {
            language.send(sender, "command.usage");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "start" -> withCountdown(args, key -> language.send(sender, key), seconds -> gameStart.start(sender, seconds));
            case "recover" -> withCountdown(args, key -> language.send(sender, key), seconds -> {
                if (recovery == null) {
                    language.send(sender, "recovery.error", Map.of("reason", language.text(sender, "recovery.phase.unavailable")));
                } else {
                    recovery.request(sender, seconds);
                }
            });
            case "status" -> status(sender, args);
            case "stop" -> stop(sender, args);
            case "config" -> registryCommands.handle(sender, args);
            case "debug" -> debugCommands.handle(sender,args);
            default -> language.send(sender, "command.unknown");
        }
        return true;
    }

    private void join(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            language.send(sender, "team.player-only");
            return;
        }
        if (gameManager.teamSelections().forcedRandom()) {
            language.send(player, "team.disabled");
            return;
        }
        if (args.length == 1) {
            teamPresenter.show(player);
            return;
        }
        TeamPreference preference;
        try {
            if (args.length != 2) throw new IllegalArgumentException();
            preference = TeamPreference.valueOf(args[1].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            language.send(player, "team.usage");
            return;
        }
        TeamSelectionService.ChoiceResult result = gameManager.teamSelections().choose(
                player.getUniqueId(), preference, configuration.get(IntConfigKey.RUNNER_COUNT));
        switch (result) {
            case DISABLED -> language.send(player, "team.disabled");
            case FULL -> language.send(player, "team.runner-full", Map.of(
                    "count", Integer.toString(configuration.get(IntConfigKey.RUNNER_COUNT))));
            case LOCKED -> language.send(player, "team.locked");
            case CHANGED, UNCHANGED -> {
                if (configuration.get(BooleanConfigKey.HIDE_ROLE_ASSIGNMENTS)) {
                    language.send(player, "team.selected-hidden");
                } else {
                    language.send(player, "team.selected", Map.of(
                            "team", language.text(player, "team.name." + preference.name().toLowerCase(Locale.ROOT))));
                }
            }
        }
    }

    static void withCountdown(String[] args, Consumer<String> error, IntConsumer action) {
        if (args.length > 2) {
            error.accept(args[0].equalsIgnoreCase("start") ? "game.start.usage" : "command.usage");
            return;
        }
        int seconds = 0;
        if (args.length == 2) {
            try {
                seconds = CommandArguments.countdown(args[1]);
            } catch (CommandArguments.InvalidArgument exception) {
                error.accept(exception.error() == CommandArguments.Error.NOT_INTEGER
                        ? "game.start.countdown-not-integer" : "game.start.countdown-out-of-range");
                return;
            }
        }
        action.accept(seconds);
    }

    private void status(CommandSender sender, String[] args) {
        if (args.length != 1) {
            language.send(sender, "command.usage");
            return;
        }
        GameSession session = gameManager.activeSession().orElse(null);
        if (session == null) {
            presentation.showIdleStatus(sender);
        } else {
            presentation.showStatus(
                    sender, session, activeGame.countdownRemaining(session.id()), Instant.now(clock));
        }
        if (recovery != null) recovery.describe(sender);
    }

    private void stop(CommandSender sender, String[] args) {
        if (args.length != 1) {
            language.send(sender, "command.usage");
            return;
        }
        if (!activeGame.stopAdmin()) {
            language.send(sender, "game.stop.none");
        }
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String alias,
            String[] args
    ) {
        boolean admin = CommandAccessPolicy.adminAllowed(sender.hasPermission(ADMIN_PERMISSION));
        if(args.length>=2&&args[0].equalsIgnoreCase("debug"))return debugCommands.tabComplete(sender,args);
        if (admin && args.length >= 2 && args[0].equalsIgnoreCase("config"))
            return registryCommands.complete(sender,args);
        List<String> candidates = new ArrayList<>();
        if (args.length == 1) {
            if (sender instanceof Player && !gameManager.teamSelections().forcedRandom()) candidates.add("join");
            if (admin) candidates.addAll(List.of("start", "status", "stop", "recover", "config", "debug"));
        } else if (args.length == 2 && args[0].equalsIgnoreCase("join") && sender instanceof Player
                && !gameManager.teamSelections().forcedRandom()) {
            candidates.addAll(List.of("hunter", "runner", "random"));
        } else if (!admin) {
            return List.of();
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("start") || args[0].equalsIgnoreCase("recover"))) {
            candidates.addAll(List.of("5", "10", "30", "60"));
        }
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return candidates.stream().filter(value -> value.startsWith(prefix)).toList();
    }
}
