package com.caxture.manhuntuniversal.fabric.render;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

final class MinecraftItemTestBootstrap {
    static void initialize() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }
}
