package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.lwjgl.vulkan.VK10;

/**
 * The game makes a new buffer view each time a pass binds a texel buffer, and destroys it after the frame. Distant
 * terrain binds hundreds of buffers in every pass, which made that the largest part of drawing it on the CPU: its
 * buffers keep one view each for as long as they live. Render thread only.
 */
public final class TexelViews {
    private static final class Kept {
        long view;
        long offset;
        long range;
        int format;
    }

    private static final Long2ObjectOpenHashMap<Kept> KEPT = new Long2ObjectOpenHashMap<>();

    private TexelViews() {}

    /** Gives a new buffer one view for its whole life; it must be closed with {@link #close}. */
    static GpuBuffer keep(GpuBuffer buffer) {
        if (buffer instanceof VulkanGpuBuffer vulkan) KEPT.put(vulkan.vkBuffer(), new Kept());
        return buffer;
    }

    static void close(GpuBuffer buffer) {
        if (buffer instanceof VulkanGpuBuffer vulkan) {
            var kept = KEPT.remove(vulkan.vkBuffer());
            var device = kept == null || kept.view == 0L ? null : PackStorage.vulkan();
            if (device != null) {
                // As the buffer itself: once the frames that may still read it are done.
                device.createCommandEncoder().queueForDestroy(() ->
                    VK10.vkDestroyBufferView(device.vkDevice(), kept.view, null));
            }
        }
        buffer.close();
    }

    /** The buffer's view, or zero when it has none yet or is not one of these. */
    public static long find(long buffer, long offset, long range, int format) {
        var kept = KEPT.get(buffer);
        return kept != null && kept.offset == offset && kept.range == range && kept.format == format ? kept.view : 0L;
    }

    /** Takes over a view just made; returns whether the caller must leave destroying it to this class. */
    public static boolean adopt(long buffer, long offset, long range, int format, long view) {
        var kept = KEPT.get(buffer);
        if (kept == null || kept.view != 0L) return false;
        kept.view = view;
        kept.offset = offset;
        kept.range = range;
        kept.format = format;
        return true;
    }
}
