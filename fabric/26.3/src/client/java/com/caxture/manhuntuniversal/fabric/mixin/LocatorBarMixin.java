// Player markers adapted from Kart-Modding/HeadTracker (719a2c7), Copyright (c) 2026 Kartonekk.
// MIT license, see META-INF/licenses/HeadTracker-LICENSE.txt.
package com.caxture.manhuntuniversal.fabric.mixin;

import com.caxture.manhuntuniversal.fabric.render.LocatorHeads;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.PlayerFaceExtractor;
import net.minecraft.client.gui.contextualbar.LocatorBar;
import net.minecraft.resources.Identifier;
import net.minecraft.world.waypoints.TrackedWaypoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LocatorBar.class)
abstract class LocatorBarMixin {
    // Only the tinted sprite overload draws waypoints. Leave vanilla placement and height arrows alone.
    @WrapOperation(method = "*", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIIII)V"))
    private void manhuntuniversal$drawMarker(GuiGraphicsExtractor graphics, RenderPipeline pipeline, Identifier sprite,
            int x, int y, int width, int height, int color, Operation<Void> original, @Local TrackedWaypoint waypoint) {
        var player = LocatorHeads.player(waypoint, width, height);
        if (player == null) {
            original.call(graphics, pipeline, sprite, x, y, width, height, color);
            return;
        }
        int border = color | 0xff000000;
        graphics.fill(x + 1, y, x + 8, y + 9, border);
        graphics.fill(x, y + 1, x + 9, y + 8, border);
        PlayerFaceExtractor.extractRenderState(graphics, player.getSkin().body().texturePath(),
                x + 1, y + 1, 7, player.showHat(), false, -1);
    }
}
