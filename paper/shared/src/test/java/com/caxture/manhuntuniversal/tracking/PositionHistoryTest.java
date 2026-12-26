package com.caxture.manhuntuniversal.tracking;

import com.caxture.manhuntuniversal.api.WorldPosition;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PositionHistoryTest {
    private final UUID id = UUID.randomUUID(), world = UUID.randomUUID(), nether = UUID.randomUUID();
    private final TrackingSessionState state = new TrackingSessionState(UUID.randomUUID());
    private final TrackingPosition from = new TrackingPosition(world, TrackingWorldKind.OVERWORLD, 48, 80, -24);
    private final TrackingPosition search = new TrackingPosition(nether, TrackingWorldKind.NETHER, 6, 80, -3);
    private final TrackingPosition actual = new TrackingPosition(nether, TrackingWorldKind.NETHER, 10, 55, -8);

    @Test void onlyConfirmedPassagesUseActualExitAndLiveLookupDoesNotChangeSavedPositions() {
        state.teleport(id, from, search, true, 0);
        assertTrue(state.history(id, null).passages().isEmpty());
        state.arrived(id, world, actual, Instant.EPOCH, 0);
        var snapshot = state.history(id, new WorldPosition(nether, 19, 56, -9));
        assertEquals(48, snapshot.lastIn(world).orElseThrow().x());
        assertEquals(19, snapshot.latest().orElseThrow().x());
        assertEquals(10, snapshot.lastPassageFrom(world).orElseThrow().exit().x());
        assertEquals(10, state.history(id, null).latest().orElseThrow().x());
        state.arrived(id, world, actual, Instant.EPOCH, 0);
        state.teleport(id, from, search, false, 0);
        state.arrived(id, world, actual, Instant.EPOCH, 0);
        state.teleport(id, from, search, true, 1);
        state.arrived(id, world, actual, Instant.EPOCH, 5);
        assertEquals(1, state.history(id, null).passages().size());
    }

    @Test void boundedHistoryFollowsParticipantAcrossRoleChanges() {
        for (int i = 0; i < 40; i++) {
            state.teleport(id, from, search, true, i);
            state.arrived(id, world, actual, Instant.EPOCH.plusSeconds(i), i);
        }
        var restored = new TrackingSessionState(UUID.randomUUID(), state.positionSnapshot());
        restored.restorePassages(state.passageSnapshot());
        var history = restored.history(id, null);
        assertEquals(32, history.passages().size());
        assertEquals(Instant.EPOCH.plusSeconds(8), history.passages().getFirst().at());
        assertEquals(2, history.positions().size());
        assertThrows(UnsupportedOperationException.class, () -> history.passages().clear());
    }

    @Test void boundsIdentifyTheSelectedStructureOnly() {
        var index = new StructureTargetIndex(8);
        var box = new StructureTargetIndex.Bounds(0, 10, -20, 40, 85, 5);
        index.recordRegion(nether, TrackingTargetId.NETHER_FORTRESS, box, java.util.List.of(box));
        assertEquals(40, index.bounds(TrackingTargetId.NETHER_FORTRESS, actual).orElseThrow().maxX());
        assertTrue(index.bounds(TrackingTargetId.BASTION_REMNANT, actual).isEmpty());
        assertTrue(index.bounds(TrackingTargetId.NETHER_FORTRESS, from).isEmpty());
    }
}
