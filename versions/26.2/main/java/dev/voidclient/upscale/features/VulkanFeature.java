package dev.voidclient.upscale.features;

/** A feature by its name in the Vulkan specification. */
public record VulkanFeature(VulkanPNextStruct struct, String name) {
    com.mojang.blaze3d.vulkan.init.VulkanFeature game() {
        return new com.mojang.blaze3d.vulkan.init.VulkanFeature(struct.game(), name, struct.offset(name));
    }
}
