package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = VulkanDevice.class, remap = false)
public interface VulkanDeviceAccessor {
    @Accessor("commandEncoder")
    VulkanCommandEncoder amethyst$commandEncoder();

    @Accessor("enabledFeatures")
    FeatureSet amethyst$enabledFeatures();
}
