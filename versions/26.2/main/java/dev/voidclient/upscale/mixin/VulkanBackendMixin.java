package dev.voidclient.upscale.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vulkan.VulkanBackend;
import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import com.mojang.blaze3d.vulkan.init.VulkanFeature;
import dev.voidclient.upscale.FrameGen;
import dev.voidclient.upscale.features.VulkanFeatureSets;
import it.unimi.dsi.fastutil.ints.Int2IntArrayMap;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Asks for the Vulkan features Amethyst uses, and for one more queue. */
@Mixin(VulkanBackend.class)
public class VulkanBackendMixin {
    @WrapOperation(method = "createDevice(JLcom/mojang/blaze3d/shaders/ShaderSource;Lcom/mojang/blaze3d/shaders/GpuDebugOptions;Ljava/lang/Runnable;)Lcom/mojang/blaze3d/systems/GpuDevice;",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanBackend;createDevice(Ljava/util/Collection;Lcom/mojang/blaze3d/vulkan/VulkanPhysicalDevice;Ljava/util/Set;)Lorg/lwjgl/vulkan/VkDevice;"))
    private VkDevice amethyst$addFeatures(Collection<String> extensions, VulkanPhysicalDevice device,
            Set<VulkanFeature> features, Operation<VkDevice> original) {
        var moreExtensions = new ArrayList<>(extensions);
        var moreFeatures = new HashSet<>(features);
        VulkanFeatureSets.add(device, moreExtensions, moreFeatures);
        return original.call(moreExtensions, device, moreFeatures);
    }

    /**
     * Creates one more queue in Minecraft's graphics queue family for frame generation to present on: presents on
     * Minecraft's own queue wait behind the next frame's rendering (so both frames would show at once), and presents
     * from a compute-only queue are very slow on NVIDIA's driver.
     */
    @WrapOperation(method = "createDevice(Ljava/util/Collection;Lcom/mojang/blaze3d/vulkan/VulkanPhysicalDevice;Ljava/util/Set;)Lorg/lwjgl/vulkan/VkDevice;",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vulkan/VulkanPhysicalDevice;queueFamilyCreateInfoMap()Lit/unimi/dsi/fastutil/ints/Int2IntMap;"))
    private static Int2IntMap mcupscaler$addPresentQueue(VulkanPhysicalDevice physicalDevice, Operation<Int2IntMap> original) {
        var queues = original.call(physicalDevice);
        var graphics = physicalDevice.graphicsQueueFamilyAndIndex();
        if (graphics == null) {
            return queues;
        }
        int family = graphics.leftInt();
        int used = queues.get(family);
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.callocInt(1);
            VK12.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice.vkPhysicalDevice(), count, null);
            var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            VK12.vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice.vkPhysicalDevice(), count, families);
            if (family >= count.get(0) || families.get(family).queueCount() <= used) {
                return queues;
            }
        }
        var more = new Int2IntArrayMap(queues);
        more.put(family, used + 1);
        FrameGen.presentQueueCreated(family, used);
        return more;
    }
}
