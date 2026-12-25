package dev.voidclient.amethyst;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.voidclient.amethyst.mixin.FrontendGpuDeviceAccessor;
import dev.voidclient.amethyst.mixin.VulkanCommandEncoderAccessor;
import dev.voidclient.amethyst.mixin.VulkanDeviceAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcReflectedResource;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What shader packs reach outside the game's own pipelines: storage buffers ({@code bufferObject.N}), custom images
 * ({@code image.<name>}, 1D, 2D or 3D, as images and as samplers), color buffers as images ({@code colorimgN}) and
 * compute programs. The game's Vulkan backend has none of these, so Amethyst makes them with Vulkan directly.
 *
 * <p>Pack programs see all of them in one descriptor set, set 1, with fixed binding numbers; the game binds its own
 * set 0 as usual. Compute programs get their set 0 pushed by Amethyst, laid out as the compiled program needs.
 */
public final class PackStorage implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("Amethyst Renderer");

    /** A {@code GpuTexture} usage bit of Amethyst's own: the texture is also made usable as a storage image. */
    public static final int STORAGE_USAGE = 1 << 9;
    /** The descriptor set of storage resources in pack programs. */
    static final int SET = 1;
    /** Binding numbers in set 1. */
    static final int BUFFERS = 0;
    static final int MAX_BUFFERS = 8;
    static final int COLOR_IMAGES = 8;
    static final int SHADOW_IMAGES = 24;
    static final int CUSTOM_IMAGES = 26;
    static final int MAX_CUSTOM = 16;
    static final int CUSTOM_SAMPLERS = CUSTOM_IMAGES + MAX_CUSTOM;
    static final int BINDINGS = CUSTOM_SAMPLERS + MAX_CUSTOM;

    private static final int GENERAL = VK_IMAGE_LAYOUT_GENERAL;

    // ---- Shared by every pack: the set layout and which pipelines use it ----

    private static long setLayout;
    private static VkDevice setLayoutDevice;
    /**
     * The pipelines whose layout has set 1. Pipeline objects, not layout handles: once a pack is closed, the driver
     * reuses its layout handles for pipelines without set 1, and binding set 1 to such a layout crashes the driver.
     */
    private static final Set<Object> STORAGE_PIPELINES = Collections.synchronizedSet(
        Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<SpvModule> STORAGE_MODULES = Collections.synchronizedSet(
        Collections.newSetFromMap(new WeakHashMap<>()));
    /** The storage of the pack being drawn, whose set 1 pack pipelines get. */
    private static volatile PackStorage active;

    /** Wraps a module's reflection so the game's pipeline builder sees only set 0, and notes whether set 1 is used. */
    public static SpvModule.Reflection hideStorageSet(SpvModule module, SpvModule.Reflection reflection) {
        boolean storage = false;
        for (var descriptor : reflection.descriptors()) {
            if (descriptor.descriptorSetIndex() != 0) {
                storage = true;
                break;
            }
        }
        if (!storage) {
            return reflection;
        }
        STORAGE_MODULES.add(module);
        return new SpvModule.Reflection() {
            @Override
            public List<SpvModule.Reflection.InterfaceVariable> inputs() {
                return reflection.inputs();
            }

            @Override
            public List<SpvModule.Reflection.InterfaceVariable> outputs() {
                return reflection.outputs();
            }

            @Override
            public List<SpvModule.Reflection.Descriptor> descriptors(int set) {
                return set == 0 ? reflection.descriptors(0) : List.of();
            }

            @Override
            public List<SpvModule.Reflection.Descriptor> descriptors() {
                return reflection.descriptors().stream().filter(d -> d.descriptorSetIndex() == 0).toList();
            }

            @Override
            public List<SpvModule.Reflection.PushConstant> pushConstants() {
                return reflection.pushConstants();
            }
        };
    }

    /** Whether one of a pipeline's programs uses set 1. */
    public static boolean usesStorage(BackendRenderPipeline.CreateInfo info) {
        for (var shader : info.shaders()) {
            if (STORAGE_MODULES.contains(shader.module())) {
                return true;
            }
        }
        return false;
    }

    public static void markStoragePipeline(Object pipeline) {
        STORAGE_PIPELINES.add(pipeline);
    }

    /** The layout of set 1, made once for the device. */
    public static synchronized long setLayout(VulkanDevice device) {
        VkDevice vk = device.vkDevice();
        if (setLayout != 0 && setLayoutDevice == vk) {
            return setLayout;
        }
        boolean geometry = hasFeature(device, "geometryShader");
        try (MemoryStack stack = stackPush()) {
            var bindings = VkDescriptorSetLayoutBinding.calloc(BINDINGS, stack);
            int stages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT | VK_SHADER_STAGE_COMPUTE_BIT
                | (geometry ? VK_SHADER_STAGE_GEOMETRY_BIT : 0);
            for (int i = 0; i < BINDINGS; i++) {
                bindings.get(i).binding(i).descriptorType(typeOf(i)).descriptorCount(1).stageFlags(stages);
            }
            // Every program gets every image of the pack: more than the 16 per stage Intel's driver takes, unless the
            // set counts against the far higher limits of such pools.
            var info = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings)
                .flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT);
            var out = stack.mallocLong(1);
            check(vkCreateDescriptorSetLayout(vk, info, null, out), "storage set layout");
            setLayout = out.get(0);
            setLayoutDevice = vk;
            return setLayout;
        }
    }

    /** The layout is shared with warm packs and must outlive the last pipeline on this device. */
    public static synchronized void releaseDevice(VulkanDevice device) {
        if (setLayoutDevice != device.vkDevice()) return;
        if (setLayout != 0) vkDestroyDescriptorSetLayout(setLayoutDevice, setLayout, null);
        setLayout = 0;
        setLayoutDevice = null;
        STORAGE_PIPELINES.clear();
        STORAGE_MODULES.clear();
        active = null;
    }

    private static int typeOf(int binding) {
        if (binding < COLOR_IMAGES) {
            return VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        }
        return binding < CUSTOM_SAMPLERS ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    }

    /** Binds the drawing pack's set 1 for a pipeline that uses it. */
    public static void bindGraphics(VkCommandBuffer commandBuffer, Object pipeline, long pipelineLayout) {
        if (STORAGE_PIPELINES.isEmpty() || !STORAGE_PIPELINES.contains(pipeline)) {
            return;
        }
        var storage = active;
        if (storage != null) {
            storage.bind(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout);
        } else {
            LOGGER.warn("A pack pipeline that uses storage was drawn with no pack storage active");
        }
    }

    /** The game's Vulkan device, or null when the game runs on another backend. */
    static VulkanDevice vulkan() {
        var device = RenderSystem.getDevice();
        if (device instanceof FrontendGpuDeviceAccessor frontend
                && frontend.amethyst$backend() instanceof VulkanDevice vulkan) {
            return vulkan;
        }
        return null;
    }

    static boolean hasFeature(VulkanDevice device, String name) {
        var features = ((VulkanDeviceAccessor) (Object) device).amethyst$enabledFeatures();
        if (features == null) {
            return false;
        }
        for (var feature : features.features()) {
            if (feature.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static void check(int result, String what) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException("Vulkan failed to make the " + what + ": " + result);
        }
    }

    // ---- One pack's resources ----

    /** A custom image from shaders.properties. */
    record ImageSpec(String name, String sampler, String format, int dimensions, boolean clear, boolean relative,
            float[] size) {}

    /** A storage buffer from shaders.properties: a fixed size, or bytes per pixel of the screen scaled. */
    record BufferSpec(int index, long size, boolean relative, float scaleX, float scaleY) {}

    private final class Image {
        final ImageSpec spec;
        final int format;
        final boolean integer;
        long image;
        long allocation;
        long view;
        int width;
        int height;
        int depth;
        boolean fresh = true;

        Image(ImageSpec spec) {
            this.spec = spec;
            this.format = vkFormat(spec.format());
            this.integer = spec.format().toUpperCase(Locale.ROOT).matches(".*[0-9](UI|I)$");
        }

        void create(int screenWidth, int screenHeight) {
            float[] size = spec.size();
            if (spec.relative()) {
                width = Math.max(1, Math.round(screenWidth * size[0]));
                height = Math.max(1, Math.round(screenHeight * (size.length > 1 ? size[1] : 1.0F)));
                depth = 1;
            } else {
                width = Math.max(1, (int) size[0]);
                height = spec.dimensions() >= 2 ? Math.max(1, (int) size[1]) : 1;
                depth = spec.dimensions() >= 3 ? Math.max(1, (int) size[2]) : 1;
            }
            int type = spec.dimensions() == 1 ? VK_IMAGE_TYPE_1D : spec.dimensions() == 2 ? VK_IMAGE_TYPE_2D
                : VK_IMAGE_TYPE_3D;
            try (MemoryStack stack = stackPush()) {
                var info = VkImageCreateInfo.calloc(stack).sType$Default().imageType(type).format(format)
                    .mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
                info.extent().set(width, height, depth);
                var allocationInfo = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
                var outImage = stack.mallocLong(1);
                var outAllocation = stack.mallocPointer(1);
                check(Vma.vmaCreateImage(vma, info, allocationInfo, outImage, outAllocation, null), "image " + spec.name());
                image = outImage.get(0);
                allocation = outAllocation.get(0);
                var viewInfo = VkImageViewCreateInfo.calloc(stack).sType$Default().image(image)
                    .viewType(spec.dimensions() == 1 ? VK_IMAGE_VIEW_TYPE_1D : spec.dimensions() == 2
                        ? VK_IMAGE_VIEW_TYPE_2D : VK_IMAGE_VIEW_TYPE_3D)
                    .format(format);
                viewInfo.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                var outView = stack.mallocLong(1);
                check(vkCreateImageView(vk, viewInfo, null, outView), "view of image " + spec.name());
                view = outView.get(0);
            } catch (RuntimeException | Error failure) {
                destroy();
                throw failure;
            }
            fresh = true;
        }

        void destroy() {
            if (view != 0) {
                vkDestroyImageView(vk, view, null);
                view = 0;
            }
            if (image != 0) {
                Vma.vmaDestroyImage(vma, image, allocation);
                image = 0;
                allocation = 0;
            }
        }
    }

    private final class Buffer {
        final BufferSpec spec;
        long buffer;
        long allocation;
        long size;
        boolean fresh = true;

        Buffer(BufferSpec spec) {
            this.spec = spec;
        }

        void create(int screenWidth, int screenHeight) {
            size = spec.relative() ? Math.max(16L, spec.size() * Math.max(1, Math.round(screenWidth * spec.scaleX()))
                * Math.max(1, Math.round(screenHeight * spec.scaleY()))) : Math.max(16L, spec.size());
            size = (size + 15) & ~15L;
            try (MemoryStack stack = stackPush()) {
                var info = VkBufferCreateInfo.calloc(stack).sType$Default().size(size)
                    .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT
                        | VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                var allocationInfo = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
                var outBuffer = stack.mallocLong(1);
                var outAllocation = stack.mallocPointer(1);
                check(Vma.vmaCreateBuffer(vma, info, allocationInfo, outBuffer, outAllocation, null),
                    "storage buffer " + spec.index() + " of " + size + " bytes");
                buffer = outBuffer.get(0);
                allocation = outAllocation.get(0);
            }
            fresh = true;
        }

        void destroy() {
            if (buffer != 0) {
                Vma.vmaDestroyBuffer(vma, buffer, allocation);
                buffer = 0;
                allocation = 0;
            }
        }
    }

    /** A compiled compute program. */
    static final class Compute {
        final String name;
        final long pipeline;
        final long layout;
        final long pushLayout;
        final long module;
        /** Set 0 bindings: binding number, descriptor type and name. */
        final List<Object[]> bindings;
        final int[] localSize;
        final int[] workGroups;
        final float[] workGroupsRender;
        /** The samplers the program reads, by name, which the renderer resolves. */
        final List<String> samplers;

        Compute(String name, long pipeline, long layout, long pushLayout, long module, List<Object[]> bindings,
                int[] localSize, int[] workGroups, float[] workGroupsRender, List<String> samplers) {
            this.name = name;
            this.pipeline = pipeline;
            this.layout = layout;
            this.pushLayout = pushLayout;
            this.module = module;
            this.bindings = bindings;
            this.localSize = localSize;
            this.workGroups = workGroups;
            this.workGroupsRender = workGroupsRender;
            this.samplers = samplers;
        }

        /** Work groups for a dispatch, from {@code workGroups}, or {@code workGroupsRender} of the given size. */
        int[] groups(int width, int height) {
            if (workGroups != null) {
                return workGroups;
            }
            float[] scale = workGroupsRender != null ? workGroupsRender : new float[] {1.0F, 1.0F};
            return new int[] {
                Math.max(1, (int) Math.ceil(width * scale[0] / Math.max(1, localSize[0]))),
                Math.max(1, (int) Math.ceil(height * scale[1] / Math.max(1, localSize[1]))),
                1};
        }
    }

    private final VulkanDevice device;
    private final VkDevice vk;
    private final long vma;
    private final List<Image> images = new ArrayList<>();
    private final Map<String, Image> imagesByName = new HashMap<>();
    private final Buffer[] buffers = new Buffer[MAX_BUFFERS];
    private final List<Compute> computes = new ArrayList<>();
    /** Descriptor pools; another is added when one is full, as sets in recorded frames must stay valid. */
    private final List<Long> pools = new ArrayList<>();
    private final Map<List<Long>, Long> sets = new HashMap<>();
    private long linearSampler;
    private long nearestSampler;
    private Buffer dummyBuffer;
    private Image dummyImage;
    /** The color buffer and shadow color views to bind as colorimg and shadowcolorimg, as raw view handles. */
    private Supplier<long[]> boundViews = () -> new long[18];
    private int screenWidth = 1;
    private int screenHeight = 1;

    private PackStorage(VulkanDevice device) {
        this.device = device;
        this.vk = device.vkDevice();
        this.vma = device.vma();
    }

    /** Storage for a pack, or null when the game does not run on Vulkan. */
    static PackStorage create(List<ImageSpec> imageSpecs, List<BufferSpec> bufferSpecs) {
        var device = vulkan();
        if (device == null) {
            return null;
        }
        var storage = new PackStorage(device);
        setLayout(device);
        try {
            // Slots in the order shaders.properties declares the images, as PackTranslator.Storage numbers them.
            for (var spec : imageSpecs) {
                if (storage.images.size() >= MAX_CUSTOM) {
                    LOGGER.warn("Shader pack image {} skipped: Amethyst holds {} custom images", spec.name(), MAX_CUSTOM);
                    continue;
                }
                if (storage.vkFormat(spec.format()) == VK_FORMAT_UNDEFINED) {
                    LOGGER.warn("Shader pack image {} has a format Amethyst does not know: {}", spec.name(), spec.format());
                    storage.images.add(null);
                    continue;
                }
                var image = storage.new Image(spec);
                storage.images.add(image);
                storage.imagesByName.put(spec.name(), image);
            }
            for (var spec : bufferSpecs) {
                if (spec.index() >= 0 && spec.index() < MAX_BUFFERS) {
                    storage.buffers[spec.index()] = storage.new Buffer(spec);
                }
            }
            storage.dummyBuffer = storage.new Buffer(new BufferSpec(-1, 16, false, 1, 1));
            storage.dummyBuffer.create(1, 1);
            storage.dummyImage = storage.new Image(new ImageSpec("amethyst_dummy", "none", "RGBA8", 2, false, false,
                new float[] {1, 1}));
            storage.dummyImage.create(1, 1);
            storage.pools.add(storage.newPool());
            try (MemoryStack stack = stackPush()) {
                storage.linearSampler = storage.sampler(stack, VK_FILTER_LINEAR);
                storage.nearestSampler = storage.sampler(stack, VK_FILTER_NEAREST);
            }
            return storage;
        } catch (RuntimeException | Error failure) {
            // Not returned or submitted: only this pack's resources are ours to roll back.
            storage.releaseOwnedResources();
            throw failure;
        }
    }

    private long newPool() {
        try (MemoryStack stack = stackPush()) {
            var sizes = VkDescriptorPoolSize.calloc(3, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(MAX_BUFFERS * POOL_SETS);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount((CUSTOM_SAMPLERS - COLOR_IMAGES) * POOL_SETS);
            sizes.get(2).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(MAX_CUSTOM * POOL_SETS);
            var info = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(POOL_SETS).pPoolSizes(sizes)
                .flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT);
            var out = stack.mallocLong(1);
            check(vkCreateDescriptorPool(vk, info, null, out), "storage descriptor pool");
            return out.get(0);
        }
    }

    private static final int POOL_SETS = 64;

    private long sampler(MemoryStack stack, int filter) {
        var info = VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(filter).minFilter(filter)
            .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
            .maxLod(0.25F);
        var out = stack.mallocLong(1);
        check(vkCreateSampler(vk, info, null, out), "image sampler");
        return out.get(0);
    }

    /** Sets which color buffer and shadow color views colorimg0-15 and shadowcolorimg0-1 are right now. */
    void boundViews(Supplier<long[]> views) {
        this.boundViews = views;
    }

    /** Roughly how much GPU memory the images and buffers hold, in bytes. */
    long bytes() {
        long total = 0;
        for (var image : allImages()) {
            if (image.view != 0) total += (long) image.width * image.height * image.depth * texelBytes(image.spec.format());
        }
        for (var buffer : allBuffers()) {
            total += buffer.size;
        }
        return total;
    }

    static int texelBytes(String format) {
        String name = format.toUpperCase(Locale.ROOT);
        if (name.startsWith("R11F") || name.startsWith("RGB10") || name.startsWith("RGB9")) return 4;
        int channels = name.replaceAll("[^RGBA].*", "").length();
        channels = channels == 3 ? 4 : Math.max(1, channels);
        return channels * (name.contains("32") ? 4 : name.contains("16") ? 2 : 1);
    }

    /** Stops pack pipelines seeing this storage while its pack waits to be switched back to. */
    void sleep() {
        if (active == this) {
            active = null;
        }
        // Coming back starts from cleared images and buffers, as a fresh load does: stale history from before the
        // switch showed as bright specks for a few seconds.
        for (var image : allImages()) image.fresh = true;
        for (var buffer : allBuffers()) buffer.fresh = true;
    }

    /** Makes this the storage pack pipelines see. */
    void activate() {
        active = this;
    }

    /** Makes the images and buffers for a screen size, the first time and when a size they follow changes. */
    void resize(int width, int height) {
        boolean changed = width != screenWidth || height != screenHeight;
        screenWidth = width;
        screenHeight = height;
        if (changed || !sets.isEmpty()) {
            // The color buffers were made again, and frames on the GPU may still use the old sets and images.
            vkDeviceWaitIdle(vk);
            forgetSets();
        }
        for (var image : images) {
            if (image == null) {
                continue;
            }
            if (image.view == 0 || changed && image.spec.relative()) {
                image.destroy();
                try {
                    image.create(width, height);
                } catch (RuntimeException exception) {
                    LOGGER.error("Shader pack image {} could not be made: {}", image.spec.name(), exception.getMessage());
                }
            }
        }
        for (var buffer : buffers) {
            if (buffer != null && (buffer.buffer == 0 || changed && buffer.spec.relative())) {
                buffer.destroy();
                try {
                    buffer.create(width, height);
                } catch (RuntimeException exception) {
                    LOGGER.error("Shader pack storage buffer {} could not be made: {}", buffer.spec.index(),
                        exception.getMessage());
                }
            }
        }
    }

    /** Forgets every descriptor set; only once the GPU is done with them. */
    private void forgetSets() {
        for (long pool : pools) {
            vkResetDescriptorPool(vk, pool, 0);
        }
        sets.clear();
    }

    /**
     * Start of a frame, outside any render pass: new images and buffers start cleared, and images with
     * {@code clear} set are cleared again every frame, as in Iris.
     */
    void beginFrame() {
        VkCommandBuffer commandBuffer = commandBuffer();
        if (commandBuffer == null) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            boolean any = false;
            for (var image : allImages()) {
                if (image.view == 0) {
                    continue;
                }
                if (image.fresh) {
                    var barrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                        .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(GENERAL).srcAccessMask(0)
                        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(image.image);
                    barrier.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, barrier);
                }
                if (image.fresh || image.spec.clear()) {
                    var range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                        .levelCount(1).layerCount(1);
                    vkCmdClearColorImage(commandBuffer, image.image, GENERAL, VkClearColorValue.calloc(stack), range);
                    any = true;
                }
                image.fresh = false;
            }
            for (var buffer : allBuffers()) {
                if (buffer.buffer != 0 && buffer.fresh) {
                    vkCmdFillBuffer(commandBuffer, buffer.buffer, 0, VK_WHOLE_SIZE, 0);
                    buffer.fresh = false;
                    any = true;
                }
            }
            if (any) {
                VulkanCommandEncoder.memoryBarrier(commandBuffer, stack);
            }
        }
    }

    private List<Image> allImages() {
        var all = new ArrayList<Image>();
        for (var image : images) {
            if (image != null) {
                all.add(image);
            }
        }
        if (dummyImage != null) all.add(dummyImage);
        return all;
    }

    private List<Buffer> allBuffers() {
        var all = new ArrayList<Buffer>();
        for (var buffer : buffers) {
            if (buffer != null) {
                all.add(buffer);
            }
        }
        if (dummyBuffer != null) all.add(dummyBuffer);
        return all;
    }

    private VkCommandBuffer commandBuffer() {
        var encoder = ((VulkanDeviceAccessor) (Object) device).amethyst$commandEncoder();
        var access = (VulkanCommandEncoderAccessor) (Object) encoder;
        if (access.amethyst$currentRenderPass() != null) {
            LOGGER.warn("Amethyst tried to record compute work inside a render pass");
            return null;
        }
        return access.amethyst$commandBuffer();
    }

    /** The set 1 for the views bound right now, made once per combination. */
    private long currentSet() {
        long[] views = boundViews.get();
        var key = new ArrayList<Long>(views.length);
        for (long view : views) {
            key.add(view);
        }
        Long set = sets.get(key);
        if (set != null) {
            return set;
        }
        try (MemoryStack stack = stackPush()) {
            var out = stack.mallocLong(1);
            var info = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pools.getLast())
                .pSetLayouts(stack.longs(setLayout(device)));
            if (vkAllocateDescriptorSets(vk, info, out) != VK_SUCCESS) {
                pools.add(newPool());
                info.descriptorPool(pools.getLast());
                check(vkAllocateDescriptorSets(vk, info, out), "storage descriptor set");
            }
            long made = out.get(0);
            var writes = VkWriteDescriptorSet.calloc(BINDINGS, stack);
            for (int binding = 0; binding < BINDINGS; binding++) {
                var write = writes.get(binding).sType$Default().dstSet(made).dstBinding(binding).descriptorCount(1)
                    .descriptorType(typeOf(binding));
                if (binding < COLOR_IMAGES) {
                    var buffer = buffers[binding] != null && buffers[binding].buffer != 0 ? buffers[binding] : dummyBuffer;
                    write.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer.buffer).offset(0)
                        .range(VK_WHOLE_SIZE));
                    continue;
                }
                long view;
                long sampler = 0;
                if (binding < CUSTOM_IMAGES) {
                    int slot = binding - COLOR_IMAGES;
                    view = slot < views.length && views[slot] != 0 ? views[slot] : dummyImage.view;
                } else if (binding < CUSTOM_SAMPLERS) {
                    int slot = binding - CUSTOM_IMAGES;
                    var image = slot < images.size() ? images.get(slot) : null;
                    view = image != null && image.view != 0 ? image.view : dummyImage.view;
                } else {
                    int slot = binding - CUSTOM_SAMPLERS;
                    var image = slot < images.size() && images.get(slot) != null && images.get(slot).view != 0
                        ? images.get(slot) : dummyImage;
                    view = image.view;
                    sampler = image.integer || !linearFilter(image.format) ? nearestSampler : linearSampler;
                }
                write.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(view).sampler(sampler)
                    .imageLayout(GENERAL));
            }
            vkUpdateDescriptorSets(vk, writes, null);
            sets.put(key, made);
            return made;
        }
    }

    private final Map<Integer, Boolean> linearFormats = new HashMap<>();

    private boolean linearFilter(int format) {
        return linearFormats.computeIfAbsent(format, key -> {
            try (MemoryStack stack = stackPush()) {
                var properties = VkFormatProperties.calloc(stack);
                vkGetPhysicalDeviceFormatProperties(vk.getPhysicalDevice(), key, properties);
                return (properties.optimalTilingFeatures() & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) != 0;
            }
        });
    }

    private static int maxVaryings;

    /** How many varyings a fragment program can read: 28 on Intel, 31 on NVIDIA and AMD, besides what is built in. */
    static int maxVaryings() {
        if (maxVaryings == 0) {
            var device = RenderSystem.tryGetDevice() == null ? null : vulkan();
            if (device == null) return 28;
            try (MemoryStack stack = stackPush()) {
                var properties = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(), properties);
                maxVaryings = Math.min(properties.limits().maxFragmentInputComponents(),
                    properties.limits().maxVertexOutputComponents()) / 4 - 1;
            }
        }
        return maxVaryings;
    }

    /** Whether the GPU can use a renderpearl format as a storage image. */
    static boolean storageCapable(GpuFormat format) {
        var device = vulkan();
        if (device == null) {
            return false;
        }
        int vkFormat = VulkanConst.toVk(format);
        try (MemoryStack stack = stackPush()) {
            var properties = VkFormatProperties.calloc(stack);
            vkGetPhysicalDeviceFormatProperties(device.vkDevice().getPhysicalDevice(), vkFormat, properties);
            return (properties.optimalTilingFeatures() & VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT) != 0;
        }
    }

    private void bind(VkCommandBuffer commandBuffer, int bindPoint, long pipelineLayout) {
        try (MemoryStack stack = stackPush()) {
            vkCmdBindDescriptorSets(commandBuffer, bindPoint, pipelineLayout, SET, stack.longs(currentSet()), null);
        }
    }

    /** The Vulkan format of an Iris internal format name, or undefined. */
    int vkFormat(String name) {
        return switch (name.toUpperCase(Locale.ROOT)) {
            case "R8" -> VK_FORMAT_R8_UNORM;
            case "RG8" -> VK_FORMAT_R8G8_UNORM;
            case "RGB8", "RGBA8" -> VK_FORMAT_R8G8B8A8_UNORM;
            case "R8_SNORM" -> VK_FORMAT_R8_SNORM;
            case "RG8_SNORM" -> VK_FORMAT_R8G8_SNORM;
            case "RGB8_SNORM", "RGBA8_SNORM" -> VK_FORMAT_R8G8B8A8_SNORM;
            case "R16" -> VK_FORMAT_R16_UNORM;
            case "RG16" -> VK_FORMAT_R16G16_UNORM;
            case "RGB16", "RGBA16" -> VK_FORMAT_R16G16B16A16_UNORM;
            case "R16_SNORM" -> VK_FORMAT_R16_SNORM;
            case "RG16_SNORM" -> VK_FORMAT_R16G16_SNORM;
            case "RGB16_SNORM", "RGBA16_SNORM" -> VK_FORMAT_R16G16B16A16_SNORM;
            case "R16F" -> VK_FORMAT_R16_SFLOAT;
            case "RG16F" -> VK_FORMAT_R16G16_SFLOAT;
            case "RGB16F", "RGBA16F" -> VK_FORMAT_R16G16B16A16_SFLOAT;
            case "R32F" -> VK_FORMAT_R32_SFLOAT;
            case "RG32F" -> VK_FORMAT_R32G32_SFLOAT;
            case "RGB32F", "RGBA32F" -> VK_FORMAT_R32G32B32A32_SFLOAT;
            case "R8I" -> VK_FORMAT_R8_SINT;
            case "R8UI" -> VK_FORMAT_R8_UINT;
            case "R16I" -> VK_FORMAT_R16_SINT;
            case "R16UI" -> VK_FORMAT_R16_UINT;
            case "R32I" -> VK_FORMAT_R32_SINT;
            case "R32UI" -> VK_FORMAT_R32_UINT;
            case "RG8I" -> VK_FORMAT_R8G8_SINT;
            case "RG8UI" -> VK_FORMAT_R8G8_UINT;
            case "RG16I" -> VK_FORMAT_R16G16_SINT;
            case "RG16UI" -> VK_FORMAT_R16G16_UINT;
            case "RG32I" -> VK_FORMAT_R32G32_SINT;
            case "RG32UI" -> VK_FORMAT_R32G32_UINT;
            case "RGB8I", "RGBA8I" -> VK_FORMAT_R8G8B8A8_SINT;
            case "RGB8UI", "RGBA8UI" -> VK_FORMAT_R8G8B8A8_UINT;
            case "RGB16I", "RGBA16I" -> VK_FORMAT_R16G16B16A16_SINT;
            case "RGB16UI", "RGBA16UI" -> VK_FORMAT_R16G16B16A16_UINT;
            case "RGB32I", "RGBA32I" -> VK_FORMAT_R32G32B32A32_SINT;
            case "RGB32UI", "RGBA32UI" -> VK_FORMAT_R32G32B32A32_UINT;
            case "R11F_G11F_B10F" -> VK_FORMAT_B10G11R11_UFLOAT_PACK32;
            case "RGB10_A2" -> VK_FORMAT_A2B10G10R10_UNORM_PACK32;
            case "RGB10_A2UI" -> VK_FORMAT_A2B10G10R10_UINT_PACK32;
            default -> VK_FORMAT_UNDEFINED;
        };
    }

    // ---- Compute programs ----

    /**
     * Compiles a translated compute program. Set 0 holds what the program reads (the frame block and samplers), in
     * the bindings the compiler gave them; set 1 is the storage set.
     */
    Compute compile(String name, String source, int[] workGroups, float[] workGroupsRender) {
        ByteBuffer spirv = compileGlsl(name, source, true);
        long pushLayout = 0, layout = 0, module = 0, pipeline = 0;
        boolean installed = false;
        try (MemoryStack stack = stackPush()) {
            var bindings = new ArrayList<Object[]>();
            int[] localSize = new int[3];
            reflect(spirv, bindings, localSize);
            nameBindings(name, source, bindings);
            var layoutBindings = VkDescriptorSetLayoutBinding.calloc(Math.max(1, bindings.size()), stack);
            for (int i = 0; i < bindings.size(); i++) {
                layoutBindings.get(i).binding((Integer) bindings.get(i)[0]).descriptorType((Integer) bindings.get(i)[1])
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            if (bindings.isEmpty()) {
                layoutBindings.limit(0);
            }
            var pushInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(layoutBindings);
            var out = stack.mallocLong(1);
            check(vkCreateDescriptorSetLayout(vk, pushInfo, null, out), "compute set layout of " + name);
            pushLayout = out.get(0);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pSetLayouts(stack.longs(pushLayout, setLayout(device)));
            check(vkCreatePipelineLayout(vk, layoutInfo, null, out), "compute pipeline layout of " + name);
            layout = out.get(0);
            var moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv);
            check(vkCreateShaderModule(vk, moduleInfo, null, out), "compute module of " + name);
            module = out.get(0);
            var stage = VkPipelineShaderStageCreateInfo.calloc(stack).sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT)
                .module(module).pName(stack.UTF8("main"));
            var pipelineInfo = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().stage(stage).layout(layout);
            check(vkCreateComputePipelines(vk, VK_NULL_HANDLE, pipelineInfo, null, out), "compute pipeline " + name);
            pipeline = out.get(0);
            var samplers = new ArrayList<String>();
            for (var binding : bindings) {
                if ((Integer) binding[1] == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER) {
                    samplers.add((String) binding[2]);
                }
            }
            var compute = new Compute(name, pipeline, layout, pushLayout, module, bindings, localSize, workGroups,
                workGroupsRender, samplers);
            computes.add(compute);
            installed = true;
            return compute;
        } finally {
            MemoryUtil.memFree(spirv);
            if (!installed) {
                if (pipeline != 0) vkDestroyPipeline(vk, pipeline, null);
                if (module != 0) vkDestroyShaderModule(vk, module, null);
                if (layout != 0) vkDestroyPipelineLayout(vk, layout, null);
                if (pushLayout != 0) vkDestroyDescriptorSetLayout(vk, pushLayout, null);
            }
        }
    }

    /**
     * The optimizer strips the names samplers are bound by. Binding numbers are given before it runs, so an
     * unoptimized compile of the same source names each binding. The optimized program is the one run: unoptimized
     * ones have lost the device on NVIDIA (Eclipse's begin).
     */
    private static void nameBindings(String name, String source, List<Object[]> bindings) {
        boolean unnamed = false;
        for (var binding : bindings) {
            unnamed |= binding[2] == null || ((String) binding[2]).isEmpty();
        }
        if (!unnamed) {
            return;
        }
        ByteBuffer plain = compileGlsl(name, source, false);
        try {
            var named = new ArrayList<Object[]>();
            reflect(plain, named, new int[3]);
            var names = new HashMap<Integer, String>();
            for (var binding : named) {
                names.put((Integer) binding[0], (String) binding[2]);
            }
            for (var binding : bindings) {
                if (binding[2] == null || ((String) binding[2]).isEmpty()) {
                    binding[2] = names.getOrDefault((Integer) binding[0], "");
                }
            }
        } finally {
            MemoryUtil.memFree(plain);
        }
    }

    private static ByteBuffer compileGlsl(String name, String source, boolean optimize) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan,
                Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_auto_bind_uniforms(options, true);
            Shaderc.shaderc_compile_options_set_optimization_level(options, optimize
                ? Shaderc.shaderc_optimization_level_performance : Shaderc.shaderc_optimization_level_zero);
            // Pack programs are far larger than LWJGL's stack, so the strings go in memory of their own.
            ByteBuffer text = MemoryUtil.memUTF8(source, false);
            ByteBuffer file = MemoryUtil.memUTF8(name);
            ByteBuffer entry = MemoryUtil.memUTF8("main");
            long result;
            try {
                result = Shaderc.shaderc_compile_into_spv(compiler, text, Shaderc.shaderc_glsl_compute_shader, file, entry,
                    options);
            } finally {
                MemoryUtil.memFree(text);
                MemoryUtil.memFree(file);
                MemoryUtil.memFree(entry);
            }
            try {
                if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                    throw new IllegalStateException(Shaderc.shaderc_result_get_error_message(result));
                }
                ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
                ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining()).order(ByteOrder.nativeOrder());
                copy.put(bytes).flip();
                return copy;
            } finally {
                Shaderc.shaderc_result_release(result);
            }
        } finally {
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private static void reflect(ByteBuffer spirv, List<Object[]> bindings, int[] localSize) {
        try (MemoryStack stack = stackPush()) {
            PointerBuffer out = stack.mallocPointer(1);
            spvc(Spvc.spvc_context_create(out));
            long context = out.get(0);
            try {
                var words = spirv.asIntBuffer();
                spvc(Spvc.spvc_context_parse_spirv(context, words, words.remaining(), out));
                long ir = out.get(0);
                spvc(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_NONE, ir,
                    Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out));
                long compiler = out.get(0);
                spvc(Spvc.spvc_compiler_create_shader_resources(compiler, out));
                long resources = out.get(0);
                int[][] kinds = {
                    {Spvc.SPVC_RESOURCE_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER},
                    {Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER},
                    {Spvc.SPVC_RESOURCE_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE},
                    {Spvc.SPVC_RESOURCE_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                };
                for (int[] kind : kinds) {
                    PointerBuffer list = stack.mallocPointer(1);
                    PointerBuffer count = stack.mallocPointer(1);
                    spvc(Spvc.spvc_resources_get_resource_list_for_type(resources, kind[0], list, count));
                    var resourceList = SpvcReflectedResource.create(list.get(0), (int) count.get(0));
                    for (int i = 0; i < count.get(0); i++) {
                        var resource = resourceList.get(i);
                        int set = Spvc.spvc_compiler_get_decoration(compiler, resource.id(), Spv.SpvDecorationDescriptorSet);
                        if (set != 0) {
                            continue;
                        }
                        int binding = Spvc.spvc_compiler_get_decoration(compiler, resource.id(), Spv.SpvDecorationBinding);
                        if (kind[1] == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE || kind[1] == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER) {
                            throw new IllegalStateException("Unmapped compute storage at set 0 binding " + binding);
                        }
                        bindings.add(new Object[] {binding, kind[1], resource.nameString()});
                    }
                }
                for (int i = 0; i < 3; i++) {
                    localSize[i] = Math.max(1, Spvc.spvc_compiler_get_execution_mode_argument_by_index(compiler,
                        Spv.SpvExecutionModeLocalSize, i));
                }
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    private static void spvc(int result) {
        if (result != Spvc.SPVC_SUCCESS) {
            throw new IllegalStateException("SPIRV-Cross could not read a compute program: " + result);
        }
    }

    /**
     * Runs a compute program between render passes. {@code samplers} gives each sampler the program reads its view
     * and sampler; {@code uniforms} gives the uniform blocks.
     */
    void dispatch(Compute compute, int[] groups, Map<String, Object[]> samplers, GpuBuffer frame, long[] indirect) {
        VkCommandBuffer commandBuffer = commandBuffer();
        if (commandBuffer == null) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commandBuffer, stack);
            vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, compute.pipeline);
            if (!compute.bindings.isEmpty()) {
                var writes = VkWriteDescriptorSet.calloc(compute.bindings.size(), stack);
                for (int i = 0; i < compute.bindings.size(); i++) {
                    var binding = compute.bindings.get(i);
                    int type = (Integer) binding[1];
                    String name = (String) binding[2];
                    var write = writes.get(i).sType$Default().dstBinding((Integer) binding[0]).descriptorCount(1)
                        .descriptorType(type);
                    if (type == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER) {
                        // Every uniform of a translated program is in Amethyst's frame block.
                        long handle = frame instanceof VulkanGpuBuffer vulkanBuffer ? vulkanBuffer.vkBuffer() : 0;
                        if (handle == 0) {
                            // A block Amethyst does not fill reads as zero.
                            handle = dummyBuffer.buffer;
                        }
                        write.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(handle).offset(0)
                            .range(VK_WHOLE_SIZE));
                    } else {
                        Object[] bound = samplers.get(name);
                        long view = bound != null && bound[0] instanceof VulkanGpuTextureView textureView
                            ? textureView.vkImageView() : dummyImage.view;
                        long sampler = bound != null && bound[1] instanceof VulkanGpuSampler gpuSampler
                            ? gpuSampler.vkSampler() : nearestSampler;
                        write.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(view).sampler(sampler)
                            .imageLayout(GENERAL));
                    }
                }
                KHRPushDescriptor.vkCmdPushDescriptorSetKHR(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, compute.layout,
                    0, writes);
            }
            bind(commandBuffer, VK_PIPELINE_BIND_POINT_COMPUTE, compute.layout);
            Buffer source = indirect != null && indirect[0] >= 0 && indirect[0] < MAX_BUFFERS ? buffers[(int) indirect[0]]
                : null;
            if (source != null && source.buffer != 0 && indirect[1] + 12 <= source.size) {
                // indirect.<program>: the counts were written into a storage buffer by an earlier program.
                vkCmdDispatchIndirect(commandBuffer, source.buffer, indirect[1]);
            } else {
                vkCmdDispatch(commandBuffer, Math.max(1, groups[0]), Math.max(1, groups[1]), Math.max(1, groups[2]));
            }
            VulkanCommandEncoder.memoryBarrier(commandBuffer, stack);
        }
    }

    /** Whether the pack has an image or sampler of this name. */
    boolean hasImage(String name) {
        return imagesByName.containsKey(name);
    }

    /** Raw view handle of a renderpearl view, for colorimg and shadowcolorimg. */
    static long viewHandle(GpuTextureView view) {
        return view instanceof VulkanGpuTextureView vulkanView ? vulkanView.vkImageView() : 0;
    }

    /** Raw sampler handle of a renderpearl sampler. */
    static long samplerHandle(GpuSampler sampler) {
        return sampler instanceof VulkanGpuSampler vulkanSampler ? vulkanSampler.vkSampler() : 0;
    }

    @Override
    public void close() {
        if (active == this) {
            active = null;
        }
        vkDeviceWaitIdle(vk);
        releaseOwnedResources();
    }

    /** Releases only per-pack handles; caller guarantees no GPU work references them. */
    private void releaseOwnedResources() {
        for (var compute : computes) {
            vkDestroyPipeline(vk, compute.pipeline, null);
            vkDestroyPipelineLayout(vk, compute.layout, null);
            vkDestroyDescriptorSetLayout(vk, compute.pushLayout, null);
            vkDestroyShaderModule(vk, compute.module, null);
        }
        computes.clear();
        for (var image : allImages()) {
            image.destroy();
        }
        for (var buffer : allBuffers()) {
            buffer.destroy();
        }
        for (long pool : pools) {
            vkDestroyDescriptorPool(vk, pool, null);
        }
        pools.clear();
        if (linearSampler != 0) {
            vkDestroySampler(vk, linearSampler, null);
            linearSampler = 0;
        }
        if (nearestSampler != 0) {
            vkDestroySampler(vk, nearestSampler, null);
            nearestSampler = 0;
        }
        sets.clear();
    }
}
