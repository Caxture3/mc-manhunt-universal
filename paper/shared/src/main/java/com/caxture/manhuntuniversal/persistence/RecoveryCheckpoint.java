package com.caxture.manhuntuniversal.persistence;

import com.caxture.manhuntuniversal.game.*;
import com.caxture.manhuntuniversal.player.*;
import org.bukkit.configuration.file.YamlConfiguration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class RecoveryCheckpoint {
    private RecoveryCheckpoint() {}

    public static byte[] encode(RuntimeCheckpoint value) {
        return RuntimeCheckpointCodec.write(value).saveToString().getBytes(StandardCharsets.UTF_8);
    }

    public static RuntimeCheckpoint read(byte[] bytes, UUID match, Instant at) throws Exception {
        if (bytes.length > 8 * 1024 * 1024) throw new IllegalArgumentException("Oversize checkpoint");
        var yaml = new YamlConfiguration();
        yaml.loadFromString(new String(bytes, StandardCharsets.UTF_8));
        RuntimeCheckpoint saved = RuntimeCheckpointCodec.read(yaml);
        var game = saved.game().orElseThrow();
        if (!game.id().equals(match) || game.state() != SessionState.RUNNING || !saved.savedAt().equals(at))
            throw new IllegalArgumentException("Invalid recovery identity");
        return saved;
    }

    public static RuntimeCheckpoint rebind(RuntimeCheckpoint saved, UUID id, Instant now) {
        var old = saved.resumedGame(now).orElseThrow();
        if (old.state() != SessionState.RUNNING || old.id().equals(id)) throw new IllegalArgumentException("Invalid session");
        var session = new SessionSnapshot(id, old.createdAt(),old.participants(),old.settings(),old.runners(),
                old.eliminated(),old.state(),old.startedAt(),old.roundStartedAt(),old.targetEndWorldId(),
                Math.incrementExact(old.revision()),old.rounds());
        var startup = saved.startup().map(plan -> new StartupPlan(id,plan.waitSeconds(),plan.positions(),
                plan.targets(),plan.anchors()));
        var spectators = new HashMap<>(saved.spectatorModes());
        spectators.replaceAll((player,mode) -> mode.sessionId().equals(old.id())
                ? new RunnerSpectatorService.OriginalMode(id,mode.gameMode()) : mode);
        return new RuntimeCheckpoint(now,Optional.of(session),0,saved.pendingResets(),saved.blindness(),
                spectators,saved.listRestores(),saved.trackingSelections(),saved.frozenConfig(),saved.positions(),startup,saved.passages());
    }
}
