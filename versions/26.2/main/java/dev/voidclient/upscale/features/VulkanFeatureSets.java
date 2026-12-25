package dev.voidclient.upscale.features;

import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan11Features;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;
import org.slf4j.LoggerFactory;

/** Later game versions have a list of optional features that mods add to; this stands in for it. */
public final class VulkanFeatureSets {
    public static final VulkanPNextStruct VK10_FEATURES_STRUCT = new VulkanPNextStruct(VkPhysicalDeviceFeatures2.class);
    public static final VulkanPNextStruct VK11_FEATURES_STRUCT = new VulkanPNextStruct(VkPhysicalDeviceVulkan11Features.class);
    public static final VulkanPNextStruct VK12_FEATURES_STRUCT = new VulkanPNextStruct(VkPhysicalDeviceVulkan12Features.class);
    private static final Set<String> ENABLED = new HashSet<>();

    private VulkanFeatureSets() {}

    /** What Amethyst would like, where the GPU has it; its own mixins add the rest. */
    public static Set<FeatureSet> optionalFeatureSets() {
        return Set.of(new FeatureSet("Amethyst terrain batches", Set.of(), Set.of(
            new VulkanFeature(VK10_FEATURES_STRUCT, "multiDrawIndirect"),
            new VulkanFeature(VK10_FEATURES_STRUCT, "drawIndirectFirstInstance"))));
    }

    /** Whether a feature of one of the sets was switched on for the device. */
    public static boolean enabled(String feature) {
        return ENABLED.contains(feature);
    }

    /** Adds every set the GPU supports to what the device is made with. */
    public static void add(VulkanPhysicalDevice device, Collection<String> extensions,
            Set<com.mojang.blaze3d.vulkan.init.VulkanFeature> features) {
        ENABLED.clear();
        for (var set : optionalFeatureSets()) {
            if (!set.extensions().stream().allMatch(device::hasDeviceExtension)
                    || !set.features().stream().allMatch(feature -> supported(device, feature))) {
                continue;
            }
            LoggerFactory.getLogger("Amethyst Renderer").info("Enabling optional Vulkan features [{}]", set.name());
            for (var extension : set.extensions()) {
                if (!extensions.contains(extension)) extensions.add(extension);
            }
            for (var feature : set.features()) {
                features.add(feature.game());
                ENABLED.add(feature.name());
            }
        }
    }

    private static boolean supported(VulkanPhysicalDevice device, VulkanFeature feature) {
        try (var stack = MemoryStack.stackPush()) {
            var found = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            var game = feature.game();
            game.struct().findOrCreateStructInPNextChain(found, stack);
            VK12.vkGetPhysicalDeviceFeatures2(device.vkPhysicalDevice(), found);
            return game.get(found);
        }
    }
}
