package com.caxture.manhuntuniversal.recovery;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import com.caxture.manhuntuniversal.game.CountdownSequence;
import com.caxture.manhuntuniversal.game.CountdownStep;
import com.caxture.manhuntuniversal.game.GameSession;
import com.caxture.manhuntuniversal.presentation.MatchPresentation;
import org.bukkit.Server;
import org.bukkit.ServerTickManager;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

/** Main-thread guard for a recovery transaction. Vanilla tick freeze explicitly excludes players. */
public final class RecoveryFreeze implements Listener, AutoCloseable {
    static final String CHANNEL = "randomanhunt:recovery_camera";
    private final Plugin plugin;
    private final Server server;
    private final MatchPresentation presentation;
    private final Map<UUID, FrozenPlayer> anchors = new HashMap<>();
    private boolean active;
    private boolean internal;
    private boolean wasFrozen;
    private int remainingSteps;
    private int ticks;
    private BukkitTask ticker;
    private BukkitTask countdown;
    private boolean blind;

    public RecoveryFreeze(JavaPlugin plugin, MatchPresentation presentation) {
        this((Plugin) plugin, presentation);
    }

    RecoveryFreeze(Plugin plugin, MatchPresentation presentation) {
        this.plugin = plugin;
        this.server = plugin.getServer();
        this.presentation = presentation;
        server.getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
    }

    public boolean active() {
        return active;
    }

    public void begin() {
        if (active) throw new IllegalStateException("Recovery already in progress");
        ServerTickManager clock = server.getServerTickManager();
        if (clock.isSprinting()) clock.stopSprinting();
        wasFrozen = clock.isFrozen();
        remainingSteps = clock.isStepping() ? clock.getFrozenTicksToRun() : 0;
        active = true;
        try {
            freezeWorld(clock);
            server.getPluginManager().registerEvents(this, plugin);
            RecoveryFreezeEvents.register(plugin, this, () -> active && !internal);
            reanchor();
            ticks = 0;
            ticker = server.getScheduler().runTaskTimer(plugin, this::maintain, 1L, 1L);
        } catch (RuntimeException | LinkageError failure) {
            release();
            throw failure;
        }
    }

    private static void freezeWorld(ServerTickManager clock) {
        if (clock.isSprinting()) clock.stopSprinting();
        if (clock.isStepping()) clock.stopStepping();
        if (!clock.isFrozen()) clock.setFrozen(true);
    }

    /** Synchronous restore writes, including cross-world teleports, may nest. */
    public void allow(Runnable work) {
        boolean previous = internal;
        internal = true;
        try {
            work.run();
        } finally {
            internal = previous;
        }
    }

    /** Adopt restored player state and discard any references to pre-restore worlds. */
    public void reanchor() {
        if (!active) throw new IllegalStateException("Recovery is not active");
        anchors.clear();
        for (Player player : server.getOnlinePlayers()) anchor(player);
    }

    private void anchor(Player player) {
        anchors.put(player.getUniqueId(), new FrozenPlayer(player));
        camera(player, true);
        if (blind) cover(player);
    }

    private void maintain() {
        freezeWorld(server.getServerTickManager());
        boolean heartbeat = ++ticks % 20 == 0;
        for (Player player : server.getOnlinePlayers()) {
            try {
                FrozenPlayer state = anchors.get(player.getUniqueId());
                if (state == null) anchor(player);
                else allow(() -> state.hold(player));
                if (heartbeat) camera(player, true);
            } catch (RuntimeException | LinkageError error) {
                plugin.getLogger().log(Level.WARNING, "Could not hold " + player.getName(), error);
            }
        }
    }

    public void countdown(GameSession session, int seconds, Runnable done) {
        if (!active || countdown != null) throw new IllegalStateException("Invalid recovery countdown state");
        if (seconds == 0) {
            done.run();
            return;
        }
        CountdownSequence sequence = new CountdownSequence(seconds);
        countdown = server.getScheduler().runTaskTimer(plugin, () -> {
            if (sequence.next() instanceof CountdownStep.Number number) {
                blind = true;
                try {
                    server.getOnlinePlayers().forEach(RecoveryFreeze::cover);
                    presentation.showCountdown(session, number.value());
                } catch (RuntimeException | LinkageError error) {
                    plugin.getLogger().log(Level.WARNING, "Could not present recovery countdown", error);
                }
            } else {
                countdown.cancel();
                countdown = null;
                done.run();
            }
        }, 0L, 20L);
    }

    // Client-only: no fake effect is ever saved on logout or included in a player snapshot.
    private static void cover(Player player) {
        player.sendPotionEffectChange(player, new PotionEffect(PotionEffectType.BLINDNESS, 40, 0, false, false, false));
    }

    private void camera(Player player, boolean lock) {
        try {
            if (plugin.isEnabled() && player.getListeningPluginChannels().contains(CHANNEL)) {
                player.sendPluginMessage(plugin, CHANNEL, new byte[]{(byte) (lock ? 1 : 0)});
            }
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not synchronize camera for " + player.getName(), error);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void joined(PlayerJoinEvent event) {
        anchor(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawned(PlayerPostRespawnEvent event) {
        anchor(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void registered(PlayerRegisterChannelEvent event) {
        if (CHANNEL.equals(event.getChannel())) camera(event.getPlayer(), true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) {
        restore(event.getPlayer());
    }

    private void restore(Player player) {
        FrozenPlayer state = anchors.remove(player.getUniqueId());
        try {
            if (state != null) allow(() -> state.restore(player));
        } finally {
            camera(player, false);
            if (blind) {
                PotionEffect original = player.getPotionEffect(PotionEffectType.BLINDNESS);
                if (original == null) player.sendPotionEffectChangeRemove(player, PotionEffectType.BLINDNESS);
                else player.sendPotionEffectChange(player, original);
            }
        }
    }

    public void release() {
        if (!active) return;
        active = false;
        try {
            if (ticker != null) ticker.cancel();
            if (countdown != null) countdown.cancel();
            ticker = countdown = null;
            HandlerList.unregisterAll(this);
            for (Player player : server.getOnlinePlayers()) {
                try {
                    restore(player);
                } catch (RuntimeException | LinkageError error) {
                    plugin.getLogger().log(Level.WARNING, "Could not release " + player.getName(), error);
                }
            }
        } finally {
            anchors.clear();
            blind = false;
            ServerTickManager clock = server.getServerTickManager();
            clock.setFrozen(wasFrozen);
            if (remainingSteps > 0) clock.stepGameIfFrozen(remainingSteps);
        }
    }

    @Override
    public void close() {
        try {
            release();
        } finally {
            server.getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
        }
    }
}
