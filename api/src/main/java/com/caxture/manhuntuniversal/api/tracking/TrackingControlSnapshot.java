package com.caxture.manhuntuniversal.api.tracking;
import java.util.*;
/** Control revision is independent of match/catalog revisions. For SELECTABLE, targetId is the live task choice. Player ID is the fixed target. @since 1.2 */
public record TrackingControlSnapshot(UUID sessionId, UUID playerId, long revision, TrackingOverrideMode mode,
                                      Optional<String> targetId, Optional<UUID> fixedPlayerId, Optional<String> ownerId,
                                      List<String> selectableTargets) {
    public TrackingControlSnapshot(UUID sessionId, UUID playerId, long revision, TrackingOverrideMode mode,
                                   Optional<String> targetId, Optional<UUID> fixedPlayerId, Optional<String> ownerId) {
        this(sessionId, playerId, revision, mode, targetId, fixedPlayerId, ownerId, List.of());
    }
    public TrackingControlSnapshot { selectableTargets = List.copyOf(selectableTargets); Objects.requireNonNull(sessionId);Objects.requireNonNull(playerId);Objects.requireNonNull(mode);
        Objects.requireNonNull(targetId);Objects.requireNonNull(fixedPlayerId);Objects.requireNonNull(ownerId);if(revision<0)throw new IllegalArgumentException("Invalid revision"); }
}
