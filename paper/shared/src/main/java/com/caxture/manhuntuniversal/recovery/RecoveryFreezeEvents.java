package com.caxture.manhuntuniversal.recovery;

import com.destroystokyo.paper.event.player.PlayerElytraBoostEvent;
import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import com.destroystokyo.paper.event.player.PlayerPickupExperienceEvent;
import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import io.papermc.paper.event.player.PlayerChangeBeaconEffectEvent;
import io.papermc.paper.event.player.PlayerLoomPatternSelectEvent;
import io.papermc.paper.event.player.PlayerPickItemEvent;
import io.papermc.paper.event.player.PlayerPurchaseEvent;
import io.papermc.paper.event.player.PlayerStonecutterRecipeSelectEvent;
import io.papermc.paper.event.player.PlayerSwapWithEquipmentSlotEvent;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.plugin.Plugin;

import java.util.function.BooleanSupplier;

/** Registered only while frozen. No participation, permission, or game-mode exemptions. */
final class RecoveryFreezeEvents {
    private final Plugin plugin;
    private final Listener owner;
    private final BooleanSupplier blocked;

    private RecoveryFreezeEvents(Plugin plugin, Listener owner, BooleanSupplier blocked) {
        this.plugin = plugin;
        this.owner = owner;
        this.blocked = blocked;
    }

    static void register(Plugin plugin, Listener owner, BooleanSupplier blocked) {
        var guard = new RecoveryFreezeEvents(plugin, owner, blocked);
        guard.block(PlayerMoveEvent.class);
        guard.block(PlayerTeleportEvent.class);
        guard.block(PlayerPortalEvent.class);
        guard.block(PlayerStartSpectatingEntityEvent.class);
        guard.block(PlayerJumpEvent.class);
        guard.block(PlayerToggleFlightEvent.class);
        guard.block(PlayerToggleSprintEvent.class);
        guard.block(PlayerToggleSneakEvent.class);
        guard.block(PlayerElytraBoostEvent.class);
        guard.block(EntityToggleGlideEvent.class);
        guard.block(EntityToggleSwimEvent.class);
        guard.block(EntityMountEvent.class);
        guard.block(EntityDismountEvent.class);

        guard.block(PlayerInteractEvent.class);
        guard.block(PlayerInteractEntityEvent.class);
        guard.block(PlayerInteractAtEntityEvent.class);
        guard.block(PlayerArmorStandManipulateEvent.class);
        guard.block(PlayerBucketEmptyEvent.class);
        guard.block(PlayerBucketFillEvent.class);
        guard.block(PlayerBucketEntityEvent.class);
        guard.block(PlayerFishEvent.class);
        guard.block(PlayerShearEntityEvent.class);
        guard.block(PlayerLeashEntityEvent.class);
        guard.block(PlayerUnleashEntityEvent.class);
        guard.block(BlockBreakEvent.class);
        guard.block(BlockDamageEvent.class);
        guard.block(BlockPlaceEvent.class);
        guard.block(SignChangeEvent.class);
        guard.block(PlayerEditBookEvent.class);
        guard.block(PlayerTakeLecternBookEvent.class);
        guard.block(PlayerBedEnterEvent.class);

        guard.block(InventoryOpenEvent.class);
        guard.block(InventoryClickEvent.class);
        guard.block(InventoryDragEvent.class);
        guard.block(EnchantItemEvent.class);
        guard.block(TradeSelectEvent.class);
        guard.block(PlayerPurchaseEvent.class);
        guard.block(PlayerChangeBeaconEffectEvent.class);
        guard.block(PlayerLoomPatternSelectEvent.class);
        guard.block(PlayerStonecutterRecipeSelectEvent.class);
        guard.block(PlayerSwapWithEquipmentSlotEvent.class);
        guard.block(PlayerPickItemEvent.class);
        guard.block(PlayerItemHeldEvent.class);
        guard.block(PlayerItemConsumeEvent.class);
        guard.block(PlayerItemDamageEvent.class);
        guard.block(PlayerDropItemEvent.class);
        guard.block(PlayerSwapHandItemsEvent.class);
        guard.block(PlayerPickupExperienceEvent.class);
        guard.block(PlayerAttemptPickupItemEvent.class);
        guard.block(EntityPickupItemEvent.class);

        guard.block(PrePlayerAttackEntityEvent.class);
        guard.block(EntityDamageEvent.class);
        guard.block(VehicleDamageEvent.class);
        guard.block(VehicleDestroyEvent.class);
        guard.block(HangingBreakByEntityEvent.class);
        guard.block(EntityShootBowEvent.class);
        guard.block(ProjectileLaunchEvent.class);
        guard.block(EntityRegainHealthEvent.class);
        guard.block(EntityExhaustionEvent.class);
        guard.block(FoodLevelChangeEvent.class);
        guard.block(EntityAirChangeEvent.class);
        guard.block(EntityCombustEvent.class);
    }

    // Cancel before regular gameplay listeners and reassert after other plugins. The class check
    // matters for events sharing a parent HandlerList. Include pre-cancelled right clicks in air.
    private <E extends Event & Cancellable> void block(Class<E> type) {
        for (var priority : new EventPriority[]{EventPriority.LOWEST, EventPriority.HIGHEST}) {
            plugin.getServer().getPluginManager().registerEvent(type, owner, priority, (listener, event) -> {
                if (type.isInstance(event) && blocked.getAsBoolean()) type.cast(event).setCancelled(true);
            }, plugin, false);
        }
    }
}
