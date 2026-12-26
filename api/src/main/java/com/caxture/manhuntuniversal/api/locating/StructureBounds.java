package com.caxture.manhuntuniversal.api.locating;

import java.util.UUID;
import java.util.Objects;

/** World-space outer bounds of a known structure, with exclusive maxima. */
public record StructureBounds(UUID worldId, double minX, double minY, double minZ,
                              double maxX, double maxY, double maxZ) {
    public StructureBounds {
        Objects.requireNonNull(worldId);
        if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
                || !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)
                || maxX <= minX || maxY <= minY || maxZ <= minZ)
            throw new IllegalArgumentException("Invalid structure bounds");
    }
}
