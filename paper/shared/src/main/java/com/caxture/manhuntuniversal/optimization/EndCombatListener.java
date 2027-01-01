package com.caxture.manhuntuniversal.optimization;

import com.caxture.manhuntuniversal.api.feature.CoreFeatureIds;
import com.caxture.manhuntuniversal.config.*;
import com.caxture.manhuntuniversal.game.*;
import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.function.BooleanSupplier;

public final class EndCombatListener implements Listener {
    private static final NamespacedKey HEALTH = new NamespacedKey("manhuntuniversal", "dragon_health");
    private record Tracked(EnderDragon dragon, DragonPerching perching) {}
    private final Map<UUID,Tracked> dragons = new HashMap<>();
    private final GameManager games;
    private final ConfigurationService config;
    private final BooleanSupplier recovering;
    private final DragonPerching.ScanTimer timer;

    public EndCombatListener(JavaPlugin plugin, GameManager games, ConfigurationService config, BooleanSupplier recovering) {
        this.games = games;
        this.config = config;
        this.recovering = recovering;
        timer = new DragonPerching.ScanTimer(plugin.getLogger());
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        for (World world : plugin.getServer().getWorlds())
            for (EnderDragon dragon : world.getEntitiesByClass(EnderDragon.class)) track(dragon);
        config.onDragonSettingsChanged(this::reconcile);
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> update(true),
                DragonPerching.INTERVAL, DragonPerching.INTERVAL);
    }

    private GameSession running() {
        return games.activeSession().filter(session -> session.state() == SessionState.RUNNING).orElse(null);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void pearl(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player) || !DamageType.ENDER_PEARL.equals(event.getDamageSource().getDamageType())
                || recovering.getAsBoolean() || running() == null
                || !config.coreEffect(CoreFeatureIds.ENDER_PEARL_DAMAGE,player,player.getLocation(),"ender-pearl-damage")) return;
        double damage = config.get(DecimalConfigKey.ENDER_PEARL_DAMAGE);
        if (damage == 0) event.setCancelled(true);
        else event.setDamage(damage);
    }

    private Tracked track(EnderDragon dragon) {
        var tracked = new Tracked(dragon,new DragonPerching());
        dragons.put(dragon.getUniqueId(),tracked);
        return tracked;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void added(EntityAddToWorldEvent event) {
        if (event.getEntity() instanceof EnderDragon dragon) {
            var tracked = track(dragon);
            if (!recovering.getAsBoolean()) update(tracked,running(),false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void removed(EntityRemoveFromWorldEvent event) {
        if (event.getEntity() instanceof EnderDragon dragon)
            dragons.computeIfPresent(dragon.getUniqueId(), (key, entry) -> entry.dragon() == dragon ? null : entry);
    }

    public void reconcile() { update(false); }

    private void update(boolean tick) {
        if (dragons.isEmpty() || recovering.getAsBoolean()) return;
        var session = running();
        for (var entry : List.copyOf(dragons.values())) update(entry,session,tick);
    }

    private void update(Tracked entry, GameSession session, boolean tick) {
        var dragon = entry.dragon();
        if (dragon.isDead() || dragon.getHealth() <= 0 || dragon.getPhase() == EnderDragon.Phase.DYING) return;
        int percent = session == null ? 100 : config.get(IntConfigKey.ENDER_DRAGON_HEALTH_PERCENT);
        if (percent != 100 && !config.coreEffect(CoreFeatureIds.ENDER_DRAGON_HEALTH,dragon,dragon.getLocation(),"dragon-health"))
            percent = 100;
        scale(dragon,percent);
        if (session == null || !config.get(BooleanConfigKey.OPTIMIZE_DRAGON_PERCHING)
                || dragon.getWorld().getEnvironment() != World.Environment.THE_END || !dragon.hasAI()
                || !config.coreEffect(CoreFeatureIds.DRAGON_PERCHING,dragon,dragon.getLocation(),"dragon-perching")) {
            entry.perching().reset(dragon,timer);
        } else if (tick) {
            boolean nearby = dragon.getWorld().getPlayers().stream().anyMatch(player ->
                    !player.isDead() && player.getGameMode() != GameMode.SPECTATOR
                    && session.participant(player.getUniqueId()).isPresent()
                    && !session.isEliminatedParticipant(player.getUniqueId())
                    && player.getLocation().distanceSquared(dragon.getLocation()) <= 192 * 192);
            entry.perching().tick(dragon,nearby,timer);
        }
    }

    // Persist the keyed modifier alongside health so a reloaded dragon above 200 HP is not
    // clamped before Paper reports its arrival. On load, always reconcile against the current match.
    static void scale(EnderDragon dragon, int percent) {
        var attribute = dragon.getAttribute(Attribute.MAX_HEALTH);
        if (attribute == null) return;
        var previous = attribute.getModifier(HEALTH);
        double amount = percent / 100.0 - 1.0;
        if (previous == null ? percent == 100 : previous.getAmount() == amount && percent != 100) return;
        double ratio = dragon.getHealth() / attribute.getValue();
        if (previous != null) attribute.removeModifier(previous);
        if (percent != 100) attribute.addModifier(new AttributeModifier(HEALTH,amount,AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        double max = attribute.getValue();
        if (ratio > 0) dragon.setHealth(Math.min(max,ratio * max));
    }

    public void close() {
        if (!recovering.getAsBoolean())
            for (var entry : List.copyOf(dragons.values())) update(entry,null,false);
        dragons.clear();
    }
}
