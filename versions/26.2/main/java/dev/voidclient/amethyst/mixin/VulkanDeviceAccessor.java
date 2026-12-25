package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = VulkanDevice.class, remap = false)
public interface VulkanDeviceAccessor {
    /** Compiled pipelines. Render thread only. */
    @Accessor("pipelineCache")
    Map<RenderPipeline, VulkanRenderPipeline> amethyst$pipelines();

    @Accessor("commandEncoder")
    VulkanCommandEncoder amethyst$commandEncoder();
}
