package com.caxture.manhuntuniversal.fabric.mixin;

import com.caxture.manhuntuniversal.fabric.render.TrackingCompassAnimation;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ItemInHandRenderer.class)
public abstract class TrackingCompassAnimationMixin {
    @Inject(method = "shouldInstantlyReplaceVisibleItem", at = @At("HEAD"), cancellable = true)
    private void manhuntUniversal$keepTrackingCompass(ItemStack previous, ItemStack current,
                                                     CallbackInfoReturnable<Boolean> callback) {
        if (TrackingCompassAnimation.onlyLodestoneChanged(previous, current)) {
            callback.setReturnValue(true);
        }
    }
}
