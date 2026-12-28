package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.worldgen.ScratchGeneration;
import net.minecraft.TracingExecutor;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The generator hands its work to the game's threads. A thread making chunks for the distance may do all of it. */
@Mixin(Util.class)
abstract class UtilMixin {
    @Inject(method = "backgroundExecutor", at = @At("HEAD"), cancellable = true)
    private static void amethyst$stayOnThisThread(CallbackInfoReturnable<TracingExecutor> callback) {
        if (ScratchGeneration.alone()) callback.setReturnValue(ScratchGeneration.HERE);
    }
}
