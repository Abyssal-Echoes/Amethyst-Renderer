package dev.voidclient.upscale.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;

/**
 * NVIDIA NGX asks for VK_KHR_get_physical_device_properties2 on the instance (core since Vulkan 1.1, but NGX looks the
 * KHR names up): enabled when available, while Minecraft assembles its instance extensions.
 */
@Mixin(VulkanInstance.class)
public class VulkanInstanceMixin {
    @Group(name = "mcupscaler$instanceExtensions", min = 1, max = 1)
    @WrapOperation(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;create(IZLjava/util/Set;Ljava/util/Set;)Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;"),
        require = 0
    )
    private VulkanDebug mcupscaler$addNgxInstanceExtensions(int level, boolean sync, Set<String> supported, Set<String> enabled, Operation<VulkanDebug> original) {
        mcupscaler$add(supported, enabled);
        return original.call(level, sync, supported, enabled);
    }

    /** Since 26.4.1. */
    @Group(name = "mcupscaler$instanceExtensions", min = 1, max = 1)
    @WrapOperation(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;create(ILjava/util/Set;Ljava/util/Set;)Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;"),
        require = 0
    )
    private VulkanDebug mcupscaler$addNgxInstanceExtensions(int level, Set<String> supported, Set<String> enabled, Operation<VulkanDebug> original) {
        mcupscaler$add(supported, enabled);
        return original.call(level, supported, enabled);
    }

    @Unique
    private static void mcupscaler$add(Set<String> supported, Set<String> enabled) {
        if (supported.contains("VK_KHR_get_physical_device_properties2")) {
            enabled.add("VK_KHR_get_physical_device_properties2");
        }
    }
}
