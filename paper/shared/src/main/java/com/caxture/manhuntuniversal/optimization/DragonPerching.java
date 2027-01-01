package com.caxture.manhuntuniversal.optimization;

import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.EnderDragon.Phase;

import java.util.logging.Level;
import java.util.logging.Logger;

/** One instance per loaded dragon. Never suppress takeoff, charges, attacks or death. */
final class DragonPerching {
    static final int INTERVAL = 5;
    static final int CIRCLE_TICKS = 600;
    static final int EXTRA_TICKS = 60;

    enum Action { NONE, APPROACH, EXTEND }
    private int circling;
    private boolean perched;
    private boolean adjusted;

    Action advance(Phase phase, boolean nearby) {
        if (phase == Phase.SEARCH_FOR_BREATH_ATTACK_TARGET || phase == Phase.ROAR_BEFORE_ATTACK
                || phase == Phase.BREATH_ATTACK) {
            circling = 0;
            boolean firstScan = !perched && phase == Phase.SEARCH_FOR_BREATH_ATTACK_TARGET;
            perched = true;
            return firstScan && nearby ? Action.EXTEND : Action.NONE;
        }
        perched = false;
        if (!nearby || phase != Phase.CIRCLING && phase != Phase.STRAFING && phase != Phase.CHARGE_PLAYER) {
            circling = 0;
        } else if (phase == Phase.CIRCLING && (circling += INTERVAL) >= CIRCLE_TICKS) {
            circling = 0;
            return Action.APPROACH;
        }
        return Action.NONE;
    }

    void tick(EnderDragon dragon, boolean nearby, ScanTimer timer) {
        Phase phase = dragon.getPhase();
        if (phase != Phase.SEARCH_FOR_BREATH_ATTACK_TARGET) adjusted = false;
        switch (advance(phase, nearby)) {
            case APPROACH -> dragon.setPhase(Phase.FLY_TO_PORTAL);
            case EXTEND -> adjusted = timer.shift(dragon, -EXTRA_TICKS);
            case NONE -> { }
        }
    }

    void reset(EnderDragon dragon, ScanTimer timer) {
        if (adjusted && dragon.getPhase() == Phase.SEARCH_FOR_BREATH_ATTACK_TARGET)
            timer.shift(dragon, EXTRA_TICKS);
        adjusted = false;
        perched = false;
        circling = 0;
    }

    // Both supported Paper builds expose phase changes, but no API for a phase's elapsed ticks.
    // Offset only the first scan's clock. Vanilla keeps turning, checking targets and taking damage.
    static final class ScanTimer {
        private final Logger logger;
        private boolean unavailable;

        ScanTimer(Logger logger) { this.logger = logger; }

        boolean shift(EnderDragon dragon, int ticks) {
            if (unavailable) return false;
            try {
                Object handle = dragon.getClass().getMethod("getHandle").invoke(dragon);
                Object manager = handle.getClass().getMethod("getPhaseManager").invoke(handle);
                Object scan = manager.getClass().getMethod("getCurrentPhase").invoke(manager);
                if (!scan.getClass().getSimpleName().equals("DragonSittingScanningPhase"))
                    throw new IllegalStateException("Unexpected dragon scanning phase");
                var field = scan.getClass().getDeclaredField("scanningTime");
                field.setAccessible(true);
                field.setInt(scan, field.getInt(scan) + ticks);
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                unavailable = true;
                logger.log(Level.WARNING, "Dragon perch duration unavailable. Keeping vanilla duration.", failure);
                return false;
            }
        }
    }
}
