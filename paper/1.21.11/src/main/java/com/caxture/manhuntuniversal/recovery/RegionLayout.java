package com.caxture.manhuntuniversal.recovery;

import org.bukkit.World;
import java.nio.file.Path;

final class RegionLayout {
    static final int BUILD = 133;
    static final String COMMIT = "55000b1";
    static Path folder(World world) {
        Path root = world.getWorldFolder().toPath();
        return switch (world.getEnvironment()) {
            case NETHER -> root.resolve("DIM-1");
            case THE_END -> root.resolve("DIM1");
            default -> root;
        };
    }
}
