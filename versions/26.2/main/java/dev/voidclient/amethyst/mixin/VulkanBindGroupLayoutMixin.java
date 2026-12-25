package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import dev.voidclient.amethyst.PackGeometry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Lets geometry programs of shader packs read what the other two stages read. */
@Mixin(value = VulkanBindGroupLayout.class, remap = false)
public abstract class VulkanBindGroupLayoutMixin {
    @ModifyArg(method = "create", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;stageFlags(I)Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;"))
    private static int amethyst$geometryReadsUniforms(int flags, @Local(argsOnly = true) VulkanDevice device) {
        return PackGeometry.stageFlags(device, flags);
    }
}
