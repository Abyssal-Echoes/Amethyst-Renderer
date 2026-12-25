package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.voidclient.amethyst.PackStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Color buffers a pack writes as images ({@code colorimg}) are made with Vulkan's storage usage. */
@Mixin(value = VulkanConst.class, remap = false)
public abstract class VulkanConstMixin {
    @Inject(method = "textureUsageToVk", at = @At("RETURN"), cancellable = true)
    private static void amethyst$storageUsage(int usage, GpuFormat format, CallbackInfoReturnable<Integer> info) {
        if ((usage & PackStorage.STORAGE_USAGE) != 0) {
            // VK_IMAGE_USAGE_STORAGE_BIT
            info.setReturnValue(info.getReturnValue() | 0x8);
        }
    }
}
