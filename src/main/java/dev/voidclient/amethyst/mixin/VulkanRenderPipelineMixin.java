package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.voidclient.amethyst.PackGeometry;
import dev.voidclient.amethyst.PackStorage;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Pack pipelines that use storage resources get Amethyst's storage set as their set 1, and pack programs with a
 * geometry program get it as a third stage.
 */
@Mixin(value = VulkanRenderPipeline.class, remap = false)
public abstract class VulkanRenderPipelineMixin {
    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkPipelineLayoutCreateInfo;pSetLayouts(Ljava/nio/LongBuffer;)Lorg/lwjgl/vulkan/VkPipelineLayoutCreateInfo;"))
    private static LongBuffer amethyst$addStorageSet(LongBuffer layouts, @Local(argsOnly = true) VulkanDevice device,
            @Local(argsOnly = true) BackendRenderPipeline.CreateInfo info) {
        if (!PackStorage.usesStorage(info)) {
            return layouts;
        }
        return MemoryStack.stackGet().longs(layouts.get(0), PackStorage.setLayout(device));
    }

    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;stageFlags(I)Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;"))
    private static int amethyst$geometryReadsUniforms(int flags, @Local(argsOnly = true) VulkanDevice device) {
        return PackGeometry.stageFlags(device, flags);
    }

    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;pStages(Lorg/lwjgl/vulkan/VkPipelineShaderStageCreateInfo$Buffer;)Lorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;"))
    private static VkPipelineShaderStageCreateInfo.Buffer amethyst$addGeometryStage(
            VkPipelineShaderStageCreateInfo.Buffer stages, @Local(argsOnly = true) VulkanDevice device,
            @Local(argsOnly = true) BackendRenderPipeline.CreateInfo info) {
        return PackGeometry.stages(device, info, stages);
    }

    @Inject(method = "compile", at = @At("RETURN"))
    private static void amethyst$recordStorage(VulkanDevice device, BackendRenderPipeline.CreateInfo info,
            CallbackInfoReturnable<VulkanRenderPipeline> result) {
        if (result.getReturnValue() != null && PackStorage.usesStorage(info)) {
            PackStorage.markStoragePipeline(result.getReturnValue());
        }
    }
}
