package dev.voidclient.upscale.features;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;

/** One of the structures Vulkan lists a GPU's features in, by its LWJGL class. */
public record VulkanPNextStruct(Class<?> type) {
    com.mojang.blaze3d.vulkan.init.VulkanPNextStruct game() {
        try (var stack = MemoryStack.stackPush()) {
            var struct = type.getMethod("calloc", MemoryStack.class).invoke(null, stack);
            type.getMethod("sType$Default").invoke(struct);
            return new com.mojang.blaze3d.vulkan.init.VulkanPNextStruct((int) type.getMethod("sType").invoke(struct),
                type.getField("SIZEOF").getInt(null));
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Unknown Vulkan structure " + type, exception);
        }
    }

    /** Where a feature is in the structure. The game itself adds the header before the first Vulkan's features. */
    long offset(String feature) {
        var fields = type == VkPhysicalDeviceFeatures2.class ? VkPhysicalDeviceFeatures.class : type;
        for (var field : fields.getFields()) {
            if (field.getType() == int.class && field.getName().equalsIgnoreCase(feature)) {
                try {
                    return field.getInt(null);
                } catch (IllegalAccessException exception) {
                    throw new IllegalStateException(exception);
                }
            }
        }
        throw new IllegalArgumentException("Unknown Vulkan feature " + feature);
    }
}
