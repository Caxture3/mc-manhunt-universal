package com.caxture.manhuntuniversal.api.locating;

import com.caxture.manhuntuniversal.api.WorldPosition;
import java.util.Objects;
import java.util.UUID;

/** Exact coordinates in the target world. Radius in blocks, bounded by the match search radius. */
public record LocationQuery(UUID sessionId, WorldPosition origin, String targetId, int radiusBlocks) {
    public static final String NETHER_PORTAL = "core:nether_portal";
    public LocationQuery {
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(origin);
        if (targetId.isBlank() || radiusBlocks < 1 || radiusBlocks > 16384)
            throw new IllegalArgumentException("Invalid location query");
    }
}
