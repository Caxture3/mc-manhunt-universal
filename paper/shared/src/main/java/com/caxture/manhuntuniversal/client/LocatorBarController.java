package com.caxture.manhuntuniversal.client;

import com.caxture.manhuntuniversal.api.paper.event.MatchRecoveryFailedEvent;
import com.caxture.manhuntuniversal.api.paper.event.MatchRecoveryRestoredEvent;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.protocol.LocatorBarStyle;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.logging.Level;

/** Paper owns visibility. Only the choice of marker is sent to modded clients. */
public final class LocatorBarController implements Listener {
    private final JavaPlugin plugin;
    private LocatorBarStyle style;

    public LocatorBarController(JavaPlugin plugin, ConfigurationService configuration) {
        this.plugin = plugin;
        var server = plugin.getServer();
        server.getMessenger().registerOutgoingPluginChannel(plugin, LocatorBarStyle.CHANNEL);
        server.getPluginManager().registerEvents(this, plugin);
        configuration.onLocatorStyleChanged(this::apply);
        apply(configuration.locatorStyle());
    }

    private void apply(LocatorBarStyle style) {
        this.style = style;
        plugin.getServer().getWorlds().forEach(this::applyRule);
        plugin.getServer().getOnlinePlayers().forEach(this::send);
    }

    private void applyRule(World world) {
        if (!Boolean.valueOf(style.enabled()).equals(world.getGameRuleValue(GameRules.LOCATOR_BAR))
                && !world.setGameRule(GameRules.LOCATOR_BAR, style.enabled())) {
            plugin.getLogger().warning("Could not update locator bar rule for " + world.getName());
        }
    }

    private void send(Player player) {
        if (!plugin.isEnabled() || !player.getListeningPluginChannels().contains(LocatorBarStyle.CHANNEL)) return;
        try {
            player.sendPluginMessage(plugin, LocatorBarStyle.CHANNEL, new byte[]{style.code()});
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not sync locator style for " + player.getName(), failure);
        }
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        applyRule(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        send(event.getPlayer());
    }

    @EventHandler
    public void onRegister(PlayerRegisterChannelEvent event) {
        if (LocatorBarStyle.CHANNEL.equals(event.getChannel())) send(event.getPlayer());
    }

    // A world snapshot can contain an older game rule. The current global setting takes precedence.
    @EventHandler
    public void onRestore(MatchRecoveryRestoredEvent event) {
        apply(style);
    }

    @EventHandler
    public void onRollback(MatchRecoveryFailedEvent event) {
        if (event.isRolledBack()) apply(style);
    }
}
