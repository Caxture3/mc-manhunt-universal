package com.caxture.manhuntuniversal.api.locating;

import com.caxture.manhuntuniversal.api.WorldPosition;
import java.util.*;

/** Last position per world and up to 32 most recent passages, both oldest first. */
public record PositionHistory(UUID sessionId, UUID playerId, List<WorldPosition> positions, List<PortalPassage> passages) {
    public PositionHistory {
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(playerId);
        positions = List.copyOf(positions);
        passages = List.copyOf(passages);
    }
    public Optional<WorldPosition> latest() { return positions.isEmpty() ? Optional.empty() : Optional.of(positions.getLast()); }
    public Optional<WorldPosition> lastIn(UUID world) { return positions.stream().filter(p -> p.worldId().equals(world)).findFirst(); }
    public Optional<PortalPassage> lastPassageFrom(UUID world) {
        return passages.reversed().stream().filter(p -> p.entrance().worldId().equals(world)).findFirst();
    }
}
