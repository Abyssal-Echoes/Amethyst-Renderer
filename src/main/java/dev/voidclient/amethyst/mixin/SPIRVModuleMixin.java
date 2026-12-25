package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import dev.voidclient.amethyst.StorageModules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hides a pack program's storage set (set 1: storage buffers, images and custom image samplers) from the game's
 * pipeline builder, which only knows its own set 0. Amethyst binds set 1 itself.
 */
@Mixin(value = SPIRVModule.class, remap = false)
public abstract class SPIRVModuleMixin {
    @Shadow
    private SpvModule.Reflection reflection;

    @Inject(method = "doReflection", at = @At("TAIL"))
    private void amethyst$hideStorageSet(CallbackInfo info) {
        if (reflection != null) {
            reflection = StorageModules.hideStorageSet((SpvModule) this, reflection);
        }
    }
}
