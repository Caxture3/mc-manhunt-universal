package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.presentation.MatchPresentation;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.ServerTickManager;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.messaging.Messenger;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryFreezeTest {
    private boolean frozen;
    private final Map<Class<?>, EventExecutor> handlers = new HashMap<>();
    private final Map<Long, Runnable> timers = new HashMap<>();
    private final List<Integer> shown = new ArrayList<>();
    private final Location anchor = new Location(null, 1, 2, 3, 4, 5);
    private Location location = anchor.clone();
    private Vector velocity = new Vector(1, 2, 3);
    private int fire = 100;

    private final Player player = proxy(Player.class, (p, method, args) -> switch (method.getName()) {
        case "getLocation" -> location.clone();
        case "teleport" -> { location = (Location) args[0]; yield true; }
        case "getVelocity" -> velocity.clone();
        case "setVelocity" -> velocity = (Vector) args[0];
        case "getFireTicks" -> fire;
        case "setFireTicks" -> fire = (int) args[0];
        case "getActivePotionEffects" -> List.of();
        case "isDead", "hasActiveItem" -> false;
        case "getFreezeTicks", "getRemainingAir", "getNoDamageTicks", "getPortalCooldown" -> 0;
        case "getFallDistance", "getSaturation", "getExhaustion" -> 0f;
        case "getAbsorptionAmount" -> 0d;
        default -> throw new AssertionError(method);
    });

    @Test
    void correctsEvenSubThresholdDriftAndRestoresMomentumAndTimers() {
        FrozenPlayer state = new FrozenPlayer(player);
        location.setPitch(5.01f);
        location.setYaw(4.02f);
        fire--;
        state.hold(player);
        assertEquals(anchor, location);
        assertEquals(100, fire);
        assertTrue(velocity.isZero());
        location.setX(1.001);
        state.hold(player);
        assertEquals(anchor, location);
        state.restore(player);
        assertEquals(new Vector(1, 2, 3), velocity);
    }

    @Test
    void permitsNestedInternalWritesAndResumesBlockingEvenAfterFailure() throws Exception {
        try (RecoveryFreeze guard = freeze()) {
            guard.begin();
            assertTrue(frozen);
            assertTrue(handlers.containsKey(EntityDamageEvent.class));
            assertTrue(handlers.containsKey(InventoryClickEvent.class));
            for (Class<?> event : handlers.keySet()) assertNotNull(event.getMethod("getHandlerList"));
            var move = new PlayerMoveEvent(player, anchor, location);
            handlers.get(PlayerMoveEvent.class).execute(guard, move);
            assertTrue(move.isCancelled());
            var interact = new PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, null, null, null);
            handlers.get(PlayerInteractEvent.class).execute(guard, interact);
            assertEquals(Event.Result.DENY, interact.useItemInHand());
            assertThrows(IllegalStateException.class, () -> guard.allow(() -> {
                guard.allow(() -> assertFalse(teleportBlocked(guard)));
                assertFalse(teleportBlocked(guard));
                throw new IllegalStateException();
            }));
            assertTrue(teleportBlocked(guard));
        }
        assertFalse(frozen);
        assertTrue(timers.isEmpty());
    }

    @Test
    void countdownCompletesOnceWhileStillFrozenAndRespectsPriorWorldFreeze() {
        frozen = true;
        try (RecoveryFreeze guard = freeze()) {
            guard.begin();
            guard.countdown(null, 2, () -> {
                assertTrue(guard.active() && frozen);
                shown.add(0);
            });
            for (int i = 0; i < 3; i++) timers.get(20L).run();
            assertEquals(List.of(2, 1, 0), shown);
            assertEquals(Set.of(1L), timers.keySet());
            guard.release();
            assertFalse(guard.active());
            assertTrue(frozen);
            assertTrue(timers.isEmpty());
        }
    }

    private boolean teleportBlocked(RecoveryFreeze guard) {
        var teleport = new PlayerTeleportEvent(player, anchor, location);
        try {
            handlers.get(PlayerTeleportEvent.class).execute(guard, teleport);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        return teleport.isCancelled();
    }

    private RecoveryFreeze freeze() {
        var clock = proxy(ServerTickManager.class, (p, method, args) -> switch (method.getName()) {
            case "isFrozen" -> frozen;
            case "setFrozen" -> frozen = (boolean) args[0];
            case "isStepping", "isSprinting" -> false;
            default -> throw new AssertionError(method);
        });
        var manager = proxy(PluginManager.class, (p, method, args) -> {
            if (method.getName().equals("registerEvent")) handlers.put((Class<?>) args[0], (EventExecutor) args[3]);
            return null;
        });
        var scheduler = proxy(BukkitScheduler.class, (p, method, args) -> {
            long period = (long) args[3];
            timers.put(period, (Runnable) args[1]);
            return proxy(BukkitTask.class, (task, cancel, unused) -> timers.remove(period));
        });
        var server = proxy(Server.class, (p, method, args) -> switch (method.getName()) {
            case "getServerTickManager" -> clock;
            case "getPluginManager" -> manager;
            case "getOnlinePlayers" -> List.of();
            case "getScheduler" -> scheduler;
            case "getMessenger" -> proxy(Messenger.class, (m, call, unused) -> null);
            default -> throw new AssertionError(method);
        });
        return new RecoveryFreeze(proxy(Plugin.class, (p, method, args) -> server),
                proxy(MatchPresentation.class, (p, method, args) -> shown.add((int) args[1])));
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
