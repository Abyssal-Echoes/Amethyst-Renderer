package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.backend.common.BaseGpuTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The last mip levels of a texture that is not square are 1 pixel in one direction. Minecraft calls that 0, and the
 * smallest levels of a shader pack's wide buffers were drawn with an area of nothing, which Vulkan does not allow.
 */
@Mixin(value = BaseGpuTexture.class, remap = false)
public class BaseGpuTextureMixin {
    @ModifyReturnValue(method = {"getWidth(I)I", "getHeight(I)I"}, at = @At("RETURN"))
    private int amethyst$atLeastOne(int size) {
        return Math.max(1, size);
    }
}
