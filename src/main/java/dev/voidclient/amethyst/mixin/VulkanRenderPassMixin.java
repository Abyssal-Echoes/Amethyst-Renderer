package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.voidclient.amethyst.PackStorage;
import dev.voidclient.amethyst.TexelViews;
import java.nio.LongBuffer;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Binds Amethyst's storage set after a pack pipeline that uses it, and reuses the buffer views of {@link TexelViews}. */
@Mixin(value = VulkanRenderPass.class, remap = false)
public abstract class VulkanRenderPassMixin {
    @Shadow
    @Final
    private VkCommandBuffer commandBuffer;

    /** Whether the view just bound outlives the frame. */
    @Unique
    private boolean amethyst$keptView;

    @WrapOperation(method = "pushDescriptors", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VK12;vkCreateBufferView(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkBufferViewCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private int amethyst$reuseView(VkDevice device, VkBufferViewCreateInfo info, VkAllocationCallbacks callbacks,
            LongBuffer view, Operation<Integer> original) {
        long found = TexelViews.find(info.buffer(), info.offset(), info.range(), info.format());
        amethyst$keptView = found != 0L;
        if (amethyst$keptView) {
            view.put(view.position(), found);
            return 0;
        }
        int result = original.call(device, info, callbacks, view);
        if (result == 0) {
            amethyst$keptView = TexelViews.adopt(info.buffer(), info.offset(), info.range(), info.format(),
                view.get(view.position()));
        }
        return result;
    }

    @WrapOperation(method = "pushDescriptors", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;queueForDestroy(Lcom/mojang/renderpearl/backend/vulkan/Destroyable;)V"))
    private void amethyst$keepView(VulkanCommandEncoder encoder, Destroyable view, Operation<Void> original) {
        if (!amethyst$keptView) original.call(encoder, view);
    }

    @Inject(method = "setPipeline", at = @At("TAIL"))
    private void amethyst$bindStorage(BackendRenderPipeline pipeline, CallbackInfo info) {
        if (pipeline instanceof VulkanRenderPipeline vulkan && !vulkan.isClosed()) {
            PackStorage.bindGraphics(commandBuffer, vulkan, vulkan.pipelineLayout());
        }
    }
}
