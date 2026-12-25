package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.voidclient.amethyst.PackStorage;
import dev.voidclient.amethyst.VulkanCompilers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanDevice.class, remap = false)
abstract class VulkanDeviceCloseMixin {
    /** Quitting while a shader pack loads: the compilers must not use a destroyed device. */
    @Inject(method = "close", at = @At("HEAD"))
    private void amethyst$stopCompilers(CallbackInfo ci) {
        VulkanCompilers.stop();
    }

    @Inject(method = "close", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VK12;vkDestroyDevice(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkAllocationCallbacks;)V"))
    private void amethyst$releaseLayout(CallbackInfo ci) {
        PackStorage.releaseDevice((VulkanDevice) (Object) this);
    }
}
