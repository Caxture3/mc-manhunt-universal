package com.caxture.manhuntuniversal.tracking;

import com.caxture.manhuntuniversal.api.WorldPosition;
import com.caxture.manhuntuniversal.api.locating.PortalPassage;
import com.caxture.manhuntuniversal.api.locating.PositionHistory;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class TrackingSessionState {
    private final UUID sessionId;
    private final Map<UUID, TrackingTargetId> runnerSelections = new HashMap<>();
    private final Map<UUID, Map<UUID, TrackingPosition>> positions = new HashMap<>();
    private final Map<UUID, TrackingPosition> latestPositions = new HashMap<>();
    private final Map<UUID, Map<TrackingWorldKind, UUID>> recentWorlds = new HashMap<>();
    private final Map<UUID, TrackingSearchToken> currentSearches = new HashMap<>();
    private long nextVersion;
    public static final int PASSAGE_LIMIT = 32;
    private record PendingPortal(TrackingPosition from, UUID destination, long tick) {}
    private final Map<UUID, PendingPortal> pendingPortals = new HashMap<>();
    private final Map<UUID, ArrayDeque<PortalPassage>> passages = new HashMap<>();

    void teleport(UUID player, TrackingPosition from, TrackingPosition to, boolean portal, long tick) {
        pendingPortals.remove(player);
        if (portal && (from.worldKind() == TrackingWorldKind.NETHER && to.worldKind() == TrackingWorldKind.OVERWORLD
                || from.worldKind() == TrackingWorldKind.OVERWORLD && to.worldKind() == TrackingWorldKind.NETHER))
            pendingPortals.put(player, new PendingPortal(from, to.worldId(), tick));
    }

    void forgetTeleport(UUID player) { pendingPortals.remove(player); }

    void arrived(UUID player, UUID source, TrackingPosition actual, Instant at, long tick) {
        var pending = pendingPortals.remove(player);
        if (pending == null || !pending.from.worldId().equals(source) || !pending.destination.equals(actual.worldId())
                || tick - pending.tick > 1) return;
        var history = passages.computeIfAbsent(player, ignored -> new ArrayDeque<>());
        if (history.size() >= PASSAGE_LIMIT) history.removeFirst();
        history.addLast(new PortalPassage(point(pending.from), point(actual), at));
        recordPosition(player, pending.from);
        recordPosition(player, actual);
    }

    private static WorldPosition point(TrackingPosition value) {
        return new WorldPosition(value.worldId(), value.x(), value.y(), value.z());
    }

    public Map<UUID, List<PortalPassage>> passageSnapshot() {
        Map<UUID, List<PortalPassage>> saved = new HashMap<>();
        passages.forEach((id, entries) -> saved.put(id, List.copyOf(entries)));
        return Map.copyOf(saved);
    }

    void restorePassages(Map<UUID, List<PortalPassage>> saved) {
        saved.forEach((id, entries) -> passages.put(id, new ArrayDeque<>(entries)));
    }

    PositionHistory history(UUID player, WorldPosition live) {
        var known = new LinkedHashMap<UUID, WorldPosition>();
        positions.getOrDefault(player, Map.of()).forEach((world, pos) -> known.put(world, point(pos)));
        if (live != null) {
            known.remove(live.worldId());
            known.put(live.worldId(), live);
        }
        return new PositionHistory(sessionId, player, List.copyOf(known.values()),
                passages.containsKey(player) ? List.copyOf(passages.get(player)) : List.of());
    }

    public TrackingSessionState(UUID sessionId) {
        this.sessionId = sessionId;
    }
    public TrackingSessionState(UUID sessionId,Map<UUID,java.util.List<TrackingPosition>> knownPositions) {
        this(sessionId);
        restorePositions(knownPositions);
    }

    public UUID sessionId() {
        return sessionId;
    }

    public TrackingTargetId toggleRunnerSelection(UUID playerId, TrackingTargetId requested) {
        TrackingTargetId next = runnerSelection(playerId) == requested
                ? TrackingTargetId.NONE : requested;
        return setRunnerSelection(playerId, next);
    }

    public TrackingTargetId setRunnerSelection(UUID playerId, TrackingTargetId selection) {
        if (selection == TrackingTargetId.NONE) {
            runnerSelections.remove(playerId);
        } else {
            runnerSelections.put(playerId, selection);
        }
        return selection;
    }

    public TrackingTargetId runnerSelection(UUID playerId) {
        return runnerSelections.getOrDefault(playerId, TrackingTargetId.NONE);
    }

    public void recordPosition(UUID playerId, TrackingPosition position) {
        Map<UUID,TrackingPosition> byWorld=positions.computeIfAbsent(playerId, ignored -> new LinkedHashMap<>());
        byWorld.remove(position.worldId());byWorld.put(position.worldId(), position);
        latestPositions.put(playerId, position);
        recentWorlds.computeIfAbsent(playerId, ignored -> new HashMap<>())
                .put(position.worldKind(), position.worldId());
    }
    public Map<UUID,java.util.List<TrackingPosition>> positionSnapshot() {
        Map<UUID,java.util.List<TrackingPosition>> saved=new HashMap<>();positions.forEach((id,byWorld)->saved.put(id,java.util.List.copyOf(byWorld.values())));return Map.copyOf(saved);
    }
    public void restorePositions(Map<UUID,java.util.List<TrackingPosition>> saved) {
        saved.forEach((id,values)->values.forEach(position->recordPosition(id,position)));
    }

    public Optional<TrackingPosition> latestPosition(UUID playerId) {
        return Optional.ofNullable(latestPositions.get(playerId));
    }

    public Optional<UUID> recentWorld(UUID playerId, TrackingWorldKind worldKind) {
        return Optional.ofNullable(recentWorlds.get(playerId)).map(worlds -> worlds.get(worldKind));
    }

    public Optional<TrackingPosition> lastPosition(UUID playerId, UUID worldId) {
        return Optional.ofNullable(positions.get(playerId)).map(byWorld -> byWorld.get(worldId));
    }

    public TrackingSearchToken newSearch(UUID playerId, TrackingTargetId target, UUID worldId) {
        TrackingSearchToken token = new TrackingSearchToken(
                sessionId, playerId, target, worldId, ++nextVersion);
        currentSearches.put(playerId, token);
        return token;
    }

    public boolean isCurrent(TrackingSearchToken token) {
        return token.sessionId().equals(sessionId)
                && token.equals(currentSearches.get(token.playerId()));
    }

    public void invalidate(UUID playerId) {
        currentSearches.remove(playerId);
    }
}
