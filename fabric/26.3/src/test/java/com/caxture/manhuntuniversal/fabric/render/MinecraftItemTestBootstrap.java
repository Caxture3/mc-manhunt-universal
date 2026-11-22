package com.caxture.manhuntuniversal.fabric.render;

import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;

final class MinecraftItemTestBootstrap {
    static void initialize() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // 26.3 binds item prototypes from data packs. These tests set their components explicitly.
        for (var item : BuiltInRegistries.ITEM) {
            var holder = item.builtInRegistryHolder();
            if (!holder.areComponentsBound()) holder.bindComponents(DataComponentMap.EMPTY);
        }
    }
}
