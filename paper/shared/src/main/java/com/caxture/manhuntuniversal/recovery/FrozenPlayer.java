package com.caxture.manhuntuniversal.recovery;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.util.Vector;

import java.util.List;

/** Player state that continues ticking under ServerTickManager.setFrozen. */
final class FrozenPlayer {
    private final Location anchor;
    private final Vector velocity;
    private final float fallDistance;
    private final int fire, freeze, invulnerability, portal, air;
    private final float exhaustion, saturation;
    private final double absorption;
    private final List<PotionEffect> effects;

    FrozenPlayer(Player player) {
        anchor = player.getLocation();
        velocity = player.getVelocity();
        fallDistance = player.getFallDistance();
        fire = player.getFireTicks();
        freeze = player.getFreezeTicks();
        invulnerability = player.getNoDamageTicks();
        portal = player.getPortalCooldown();
        air = player.getRemainingAir();
        exhaustion = player.getExhaustion();
        saturation = player.getSaturation();
        absorption = player.getAbsorptionAmount();
        effects = List.copyOf(player.getActivePotionEffects());
    }

    void hold(Player player) {
        if (player.isDead()) return;
        // Paper's move event has position and angle thresholds. Correct even sub-threshold drift.
        if (!anchor.equals(player.getLocation())) player.teleport(anchor.clone());
        if (!player.getVelocity().isZero()) player.setVelocity(new Vector());
        if (player.hasActiveItem()) player.clearActiveItem();
        timers(player);
    }

    void restore(Player player) {
        if (player.isDead()) return;
        timers(player);
        if (!velocity.equals(player.getVelocity())) player.setVelocity(velocity.clone());
    }

    private void timers(Player player) {
        if (player.getFallDistance() != fallDistance) player.setFallDistance(fallDistance);
        if (player.getFireTicks() != fire) player.setFireTicks(fire);
        if (player.getFreezeTicks() != freeze) player.setFreezeTicks(freeze);
        if (player.getNoDamageTicks() != invulnerability) player.setNoDamageTicks(invulnerability);
        if (player.getPortalCooldown() != portal) player.setPortalCooldown(portal);
        if (player.getRemainingAir() != air) player.setRemainingAir(air);
        if (player.getExhaustion() != exhaustion) player.setExhaustion(exhaustion);
        if (player.getSaturation() != saturation) player.setSaturation(saturation);
        for (PotionEffect effect : effects) {
            PotionEffect current = player.getPotionEffect(effect.getType());
            if (current == null || current.isShorterThan(effect)) player.addPotionEffect(effect);
        }
        if (player.getAbsorptionAmount() != absorption) player.setAbsorptionAmount(absorption);
    }
}
