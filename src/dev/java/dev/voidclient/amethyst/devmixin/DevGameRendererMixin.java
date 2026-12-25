package dev.voidclient.amethyst.devmixin;

import dev.voidclient.amethyst.FrameRecorder;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Applied after Amethyst's own, so a recording has the finished picture. */
@Mixin(value = GameRenderer.class, priority = 2000)
abstract class DevGameRendererMixin {
    @Inject(method = "renderLevel", at = @At("TAIL"))
    private void amethyst$record(CallbackInfo callback) {
        FrameRecorder.frame();
    }
}
