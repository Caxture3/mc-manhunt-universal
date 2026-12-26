package com.caxture.manhuntuniversal.api.locating;

import com.caxture.manhuntuniversal.api.WorldPosition;
import java.time.Instant;
import java.util.Objects;

/** Successful Nether portal traversal, including the actual arrival rather than the search origin. */
public record PortalPassage(WorldPosition entrance, WorldPosition exit, Instant at) {
    public PortalPassage {
        Objects.requireNonNull(at);
        if (entrance.worldId().equals(exit.worldId())) throw new IllegalArgumentException("Same-world passage");
    }
}
