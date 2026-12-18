package com.caxture.manhuntuniversal.recovery;

import org.bukkit.World;
import java.nio.file.Path;

final class RegionLayout {
    static final int BUILD = 200;
    static final String COMMIT = "09ee222";
    static Path folder(World world) {
        Path root = world.getWorldFolder().toPath();
        return root; // Paper 26 exposes the dimension folder itself.
    }
}
