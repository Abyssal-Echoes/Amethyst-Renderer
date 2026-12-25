package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.GraphicsProfiles;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Options.class)
abstract class OptionsMixin {
    @Inject(method = "getEffectiveRenderDistance", at = @At("RETURN"), cancellable = true)
    private void amethyst$applyProfile(CallbackInfoReturnable<Integer> callback) {
        int limit = GraphicsProfiles.terrainLimit();
        if (limit > 0) {
            callback.setReturnValue(Math.min(limit, callback.getReturnValueI()));
        }
    }
}
