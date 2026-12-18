package com.caxture.manhuntuniversal.recovery;

import com.caxture.manhuntuniversal.config.PlayerStartPositions;
import com.caxture.manhuntuniversal.game.*;
import com.caxture.manhuntuniversal.persistence.*;
import com.caxture.manhuntuniversal.player.*;
import com.caxture.manhuntuniversal.recovery.store.RecoveryStore;
import org.bukkit.GameMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryCheckpointTest {
    @Test void pausesAllMatchClocksAndRekeysStartupAndElimination() throws Exception {
        var games = new GameManager(new RoleAssigner(new Random(77)));
        var a = new Participant(UUID.randomUUID(),"A");
        var b = new Participant(UUID.randomUUID(),"B");
        var c = new Participant(UUID.randomUUID(),"C");
        var settings = new MatchSettings(2,false,new TrackingSettingsSnapshot(512,30,4096));
        var start = Instant.EPOCH.plusSeconds(100);
        GameSession session = games.start(List.of(a,b,c),settings,Instant.EPOCH).session().orElseThrow();
        games.activate(session.id(),start);
        UUID dead = session.runnerIds().getFirst();
        games.eliminateParticipant(session.id(),dead,Optional.empty(),start.plusSeconds(5));
        Instant at = start.plusSeconds(8);
        var startup = new StartupPlan(session.id(),30,PlayerStartPositions.defaults(),Map.of(),Map.of());
        var saved = new RuntimeCheckpoint(at,Optional.of(session.snapshot()),0,Set.of(),Map.of(),
                Map.of(dead,new RunnerSpectatorService.OriginalMode(session.id(),GameMode.SURVIVAL)),
                Map.of(),Map.of(),Map.of(),Map.of(),Optional.of(startup));
        byte[] data = RecoveryCheckpoint.encode(saved);
        var decoded = RecoveryCheckpoint.read(data,session.id(),at);
        UUID next = UUID.randomUUID();
        var resumed = RecoveryCheckpoint.rebind(decoded,next,at.plusSeconds(800));
        assertEquals(next,resumed.startup().orElseThrow().sessionId());
        assertEquals(next,resumed.spectatorModes().get(dead).sessionId());
        var game = resumed.game().orElseThrow();
        assertEquals(Set.of(dead),game.eliminated());
        assertEquals(start.plusSeconds(800),game.startedAt().orElseThrow());
        assertEquals(start.plusSeconds(800),game.roundStartedAt().orElseThrow());
        assertEquals(session.runnerIds(),game.runners());
        assertTrue(game.revision() > session.revision());
        assertThrows(IllegalArgumentException.class,() -> RecoveryCheckpoint.read(data,next,at));
        assertThrows(IllegalArgumentException.class,() -> RecoveryCheckpoint.read(data,session.id(),at.plusSeconds(1)));
        assertThrows(IllegalArgumentException.class,() -> RecoveryCheckpoint.rebind(saved,session.id(),at));
    }

    @Test void idleBaselineStaysUnpublishedUntilFirstFormalSnapshot(@TempDir Path path) throws Exception {
        RecoveryStore store = new RecoveryStore(path);
        UUID id = UUID.randomUUID();
        store.resetStage();
        store.stage(Map.of("base",new byte[]{1},"removed",new byte[]{2}),Set.of());
        assertTrue(store.available().isEmpty());
        store.beginPrepared(id);
        store.commit(id,Instant.EPOCH,Map.of("live",new byte[]{3}),Set.of("removed"));
        store.finish(id,Instant.EPOCH.plusSeconds(15));
        RecoveryStore restarted = new RecoveryStore(path);
        assertEquals(Set.of("base","live"),restarted.keys());
        assertTrue(restarted.sameObject(false,"base",new byte[]{1}));
        assertFalse(restarted.sameObject(false,"base",new byte[]{3}));
    }
}
