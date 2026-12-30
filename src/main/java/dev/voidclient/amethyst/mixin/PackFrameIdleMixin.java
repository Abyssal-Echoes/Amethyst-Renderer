package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 26.3 Vulkan loader only. Once the frame is complete the vanilla limiter would otherwise park. */
@Mixin(FramerateLimiter.class)
abstract class PackFrameIdleMixin {
    @Shadow private static long lastFrameTime;

    @Inject(method = "limitDisplayFPS", at = @At("HEAD"))
    private static void amethyst$useIdleBudget(int limit, CallbackInfo info) {
        if (limit > 0) ShaderPacks.packFrameIdle(lastFrameTime + 1_000_000_000L / limit);
    }
}
