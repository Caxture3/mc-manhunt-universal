package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.player.PlayerResetService;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Player files form an independent namespace from world data. All Bukkit access is main-thread only. */
public final class RecoveryPlayers implements Listener {
    private final RecoveryPlayerNative bridge = new RecoveryPlayerNative();
    private final RecoveryPlayerFiles files = new RecoveryPlayerFiles(
            bridge.directory("PLAYER_DATA_DIR"), bridge.directory("PLAYER_ADVANCEMENTS_DIR"),
            bridge.directory("PLAYER_STATS_DIR"));
    private final Map<String, byte[]> departed = new HashMap<>();
    private final UUID overworld;

    public RecoveryPlayers() {
        // Resolve before the temporary holding world exists. Never keep a reference to the old world.
        overworld = Bukkit.getWorlds().stream().filter(w -> w.getEnvironment() == World.Environment.NORMAL)
                .findFirst().orElseThrow().getUID();
        Bukkit.getPluginManager().registerEvents(this, JavaPlugin.getProvidingPlugin(RecoveryPlayers.class));
        for (Player p : Bukkit.getOnlinePlayers()) bridge.restoreMenu(p);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void joined(PlayerJoinEvent event) {
        bridge.restoreMenu(event.getPlayer());
    }

    void clearMenu(Player player) { bridge.clearMenu(player); }

    void clearDeparted() { departed.clear(); }

    /** The quit event still has a live ServerPlayer, before the connection is torn down. */
    public void quit(Player player) {
        bridge.capture(player, departed);
    }

    /** I/O worker baseline. Merge capture(false) on top so live and just-departed players win. */
    public Map<String, byte[]> offline() {
        Map<String, byte[]> out = new HashMap<>();
        try {
            files.readInto(out);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read player files", failure);
        }
        return Map.copyOf(out);
    }

    public Map<String, byte[]> capture(boolean full) {
        Map<String, byte[]> out = full ? new HashMap<>(offline()) : new HashMap<>();
        out.putAll(departed);
        for (Player player : Bukkit.getOnlinePlayers()) bridge.capture(player, out);
        departed.clear();
        return Map.copyOf(out);
    }

    public void validate(Map<String, byte[]> data) {
        inspect(data);
    }

    private Map<UUID, RecoveryPlayerNative.Destination> inspect(Map<String, byte[]> data) {
        Map<UUID, RecoveryPlayerNative.Destination> destinations = new HashMap<>();
        RecoveryPlayerFiles.visit(data, (entry, bytes) -> {
            switch (entry.kind()) {
                case DATA -> destinations.put(entry.id(), bridge.inspect(entry.id(), bytes));
                case OLD -> { /* opaque backup, never loaded in place of the current record */ }
                case STATS, ADVANCEMENTS -> {
                    if (!JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).isJsonObject()) {
                        throw new IllegalArgumentException("Invalid player JSON " + entry);
                    }
                }
            }
        });
        return destinations;
    }

    public void restore(Map<String, byte[]> data) {
        var destinations = inspect(data);
        var online = List.copyOf(Bukkit.getOnlinePlayers());
        Map<UUID, Location> targets = new HashMap<>();
        for (Player p : online) {
            var saved = destinations.get(p.getUniqueId());
            if (saved != null) targets.put(p.getUniqueId(), saved.location());
        }
        try {
            files.replace(data);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot install recovered player files", failure);
        }
        departed.clear();
        var vehicles = new ArrayList<Runnable>();
        for (Player p : online) {
            if (!p.isOnline()) continue; // their next login reads the restored files
            UUID id = p.getUniqueId();
            var saved = destinations.get(id);
            if (p.isDead()) p.spigot().respawn();
            bridge.clearMenu(p);
            p.closeInventory();
            p.clearActiveItem();
            p.clearActivePotionEffects();
            p.getInventory().clear();
            p.getEnderChest().clear();
            bridge.clearRecipes(p);
            if (saved == null) {
                resetOutsider(p);
            } else {
                p.setGameMode(saved.mode());
                teleport(p, targets.get(id));
                // Cross-world transfer must go through Paper before loading position and motion.
                vehicles.add(bridge.load(p, data.get("players/data/" + id)));
                if (!id.equals(p.getUniqueId())) throw new IllegalStateException("Player identity changed " + id);
            }
            bridge.synchronize(p, data.get("players/stats/" + id));
        }
        vehicles.forEach(Runnable::run);
    }

    private void resetOutsider(Player player) {
        player.setGameMode(Bukkit.getDefaultGameMode());
        new PlayerResetService(Bukkit.getServer()).reset(player);
        player.setRespawnLocation(null);
        player.setLastDeathLocation(null);
        player.setFreezeTicks(0);
        player.setNoDamageTicks(0);
        player.setPortalCooldown(0);
        player.setVelocity(new Vector());
        player.setFlying(false);
        player.getInventory().setHeldItemSlot(0);
        teleport(player, Objects.requireNonNull(Bukkit.getWorld(overworld), "Missing overworld").getSpawnLocation());
    }

    private static void teleport(Player player, Location location) {
        if (!player.teleport(location)) throw new IllegalStateException("Unable to restore player " + player.getUniqueId());
    }
}
