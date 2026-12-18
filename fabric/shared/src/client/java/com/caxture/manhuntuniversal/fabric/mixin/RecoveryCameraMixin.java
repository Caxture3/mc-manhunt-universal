package com.caxture.manhuntuniversal.fabric.mixin;

import com.caxture.manhuntuniversal.fabric.recovery.RecoveryCamera;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class RecoveryCameraMixin {
    // Both versions clear the accumulated mouse deltas in the caller, even if turnPlayer returns early.
    @Inject(method = "turnPlayer(D)V", at = @At("HEAD"), cancellable = true)
    private void manhuntUniversal$freezeCamera(double elapsed, CallbackInfo callback) {
        if (RecoveryCamera.locked()) callback.cancel();
    }
}
