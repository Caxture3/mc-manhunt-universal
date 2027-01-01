package com.caxture.manhuntuniversal.optimization;

import org.junit.jupiter.api.Test;
import static com.caxture.manhuntuniversal.optimization.DragonPerching.Action.*;
import static org.bukkit.entity.EnderDragon.Phase.*;
import static org.junit.jupiter.api.Assertions.*;

class DragonPerchingTest {
    private final DragonPerching flight = new DragonPerching();

    @Test void onlyRequestsApproachWhileCirclingAndDoesNotInterruptOtherPhases() {
        for (int i = 0; i < 119; i++) assertEquals(NONE,flight.advance(CIRCLING,true));
        assertEquals(NONE,flight.advance(STRAFING,true));
        assertEquals(NONE,flight.advance(CHARGE_PLAYER,true));
        assertEquals(APPROACH,flight.advance(CIRCLING,true));
        assertEquals(NONE,flight.advance(CIRCLING,true));
        for (var phase : java.util.List.of(FLY_TO_PORTAL, LAND_ON_PORTAL, LEAVE_PORTAL, DYING, HOVER))
            assertEquals(NONE,flight.advance(phase,true));
    }

    @Test void extraScanIsOncePerLandingAndNeverBlocksTakeoff() {
        assertEquals(NONE,flight.advance(LAND_ON_PORTAL,true));
        assertEquals(EXTEND,flight.advance(SEARCH_FOR_BREATH_ATTACK_TARGET,true));
        assertEquals(NONE,flight.advance(SEARCH_FOR_BREATH_ATTACK_TARGET,true));
        assertEquals(NONE,flight.advance(ROAR_BEFORE_ATTACK,true));
        assertEquals(NONE,flight.advance(BREATH_ATTACK,true));
        assertEquals(NONE,flight.advance(SEARCH_FOR_BREATH_ATTACK_TARGET,true));
        assertEquals(NONE,flight.advance(LEAVE_PORTAL,true));
        assertEquals(EXTEND,flight.advance(SEARCH_FOR_BREATH_ATTACK_TARGET,true));
    }

    @Test void anEmptyArenaDoesNotAccumulateFlightOrExtendScanning() {
        for (int i = 0; i < 240; i++) assertEquals(NONE,flight.advance(CIRCLING,false));
        assertEquals(NONE,flight.advance(SEARCH_FOR_BREATH_ATTACK_TARGET,false));
        assertEquals(NONE,flight.advance(CIRCLING,true));
        assertEquals(NONE,flight.advance(LEAVE_PORTAL,true));
        assertEquals(NONE,flight.advance(BREATH_ATTACK,true));
        assertEquals(NONE,flight.advance(SEARCH_FOR_BREATH_ATTACK_TARGET,true));
    }
}
