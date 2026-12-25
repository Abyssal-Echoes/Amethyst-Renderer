package dev.voidclient.amethyst.capture.mixin;

import dev.voidclient.amethyst.capture.FrameCapture;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class CaptureMixin {
    @Inject(method = "runTick", at = @At("TAIL"))
    private void amethyst$recordFrame(boolean advanceTime, CallbackInfo callback) {
        if (FrameCapture.ENABLED) {
            FrameCapture.onFrame((Minecraft) (Object) this);
        }
    }
}
