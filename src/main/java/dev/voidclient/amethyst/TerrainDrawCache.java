package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import org.lwjgl.system.MemoryUtil;

/**
 * Remembers what the current draw list was built from and owns its GPU copy.
 *
 * <p>One device-local buffer holds the section instances followed by the indirect commands. It is
 * rewritten in place, as the game does for its own instance data: the encoder adds a full barrier
 * after each render pass and each copy, so earlier frames finish reading before the data changes.
 */
final class TerrainDrawCache implements AutoCloseable {
    private static final int INSTANCE_INTS = TerrainVertices.INSTANCE_INTS;
    private static final int INSTANCE_BYTES = INSTANCE_INTS * Integer.BYTES;
    private static final int MIN_BUFFER_BYTES = 256 * 1024;

    /** Only touched by the render thread, which performs every terrain upload. */
    private static long uploadRevision;

    private boolean valid;
    private SectionRenderDispatcher dispatcher;
    private RenderSection[] sections = new RenderSection[0];
    private SectionMesh[] meshes = new SectionMesh[0];
    private long[] positions = new long[0];
    private float[] visibility = new float[0];
    private int[] instanceIndex = new int[0];
    private int[] instances = new int[0];
    private int[] fading = new int[0];
    private int fadeCount;
    private long lastFadeUpdate;
    private int count;
    private long revision;
    private long fadeDuration;
    private boolean ordered;
    private DirectionalTerrain.View view;

    private IntBuffer staging;
    private int instanceCount;
    private GpuBuffer buffer;

    static void invalidateTerrainUploads() {
        uploadRevision++;
    }

    /** Returns whether the existing draw list is still correct, after refreshing any fading sections. */
    boolean reuse(SectionRenderDispatcher current, List<RenderSection> visible, boolean ordered,
            long fadeDuration, DirectionalTerrain.View view, long now) {
        if (!valid || dispatcher != current || count != visible.size() || revision != uploadRevision
                || this.ordered != ordered || this.fadeDuration != fadeDuration
                || (view == null ? this.view != null : !view.equals(this.view))) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            var section = visible.get(i);
            if (section != sections[i] || section.getSectionNode() != positions[i]
                    || section.getSectionMesh() != meshes[i]) {
                return false;
            }
        }
        // Uploads and replacements invalidate the list above. A fully visible instance stays visible until then.
        if (fadeCount > 0 && lastFadeUpdate != now) {
            lastFadeUpdate = now;
            int first = instanceCount;
            int last = -1;
            for (int j = fadeCount - 1; j >= 0; j--) {
                int i = fading[j];
                float value = sections[i].getVisibility(now, fadeDuration);
                if (value >= 1.0F) {
                    fading[j] = fading[--fadeCount];
                }
                if (value != visibility[i]) {
                    int instance = instanceIndex[i];
                    visibility[i] = value;
                    int end = instance + instances[i];
                    for (int at = instance; at < end; at++) {
                        staging.put(at * INSTANCE_INTS + 3, Float.floatToRawIntBits(value));
                    }
                    first = Math.min(first, instance);
                    last = Math.max(last, end - 1);
                }
            }
            if (last >= first) {
                write(first * INSTANCE_INTS, (last - first + 1) * INSTANCE_INTS);
            }
        }
        return true;
    }

    /** Starts recording the inputs of a new draw list. The list is unusable until {@link #upload}. */
    void begin(SectionRenderDispatcher current, int size, boolean ordered, long fadeDuration,
            DirectionalTerrain.View view) {
        valid = false;
        if (size > sections.length) {
            int capacity = Math.max(size, sections.length * 2);
            sections = new RenderSection[capacity];
            meshes = new SectionMesh[capacity];
            positions = new long[capacity];
            visibility = new float[capacity];
            instanceIndex = new int[capacity];
            instances = new int[capacity];
            fading = new int[capacity];
        } else if (count > size) {
            Arrays.fill(sections, size, count, null);
            Arrays.fill(meshes, size, count, null);
        }
        fadeCount = 0;
        dispatcher = current;
        count = size;
        this.ordered = ordered;
        this.fadeDuration = fadeDuration;
        this.view = view;
        revision = uploadRevision;
    }

    /** Records one visible section and its entries in the instance buffer: none when it has nothing to draw. */
    void record(int index, RenderSection section, long position, SectionMesh mesh, int instance, int instances,
            float visibility) {
        sections[index] = section;
        positions[index] = position;
        meshes[index] = mesh;
        if (instances > 0 && visibility < 1.0F) {
            fading[fadeCount++] = index;
            instanceIndex[index] = instance;
            this.instances[index] = instances;
            this.visibility[index] = visibility;
        }
    }

    /** Returns an empty staging buffer with room for the list. Write the instances first, then the commands. */
    IntBuffer stage(int instances, int commands) {
        int ints = instances * INSTANCE_INTS + commands * CommandList.INTS;
        if (staging == null || staging.capacity() < ints) {
            if (staging != null) {
                MemoryUtil.memFree(staging);
                staging = null;
            }
            staging = MemoryUtil.memAllocInt(capacityFor((long) ints * Integer.BYTES) / Integer.BYTES);
        }
        instanceCount = instances;
        return staging.clear();
    }

    /** Copies the staged list to the GPU. */
    void upload() {
        int ints = staging.position();
        long bytes = (long) ints * Integer.BYTES;
        if (bytes > 0) {
            if (buffer == null || buffer.size() < bytes) {
                closeBuffer();
                buffer = RenderSystem.getDevice().createBuffer(() -> "Amethyst terrain draws",
                    GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST,
                    (long) capacityFor(bytes));
            }
            write(0, ints);
        }
        valid = true;
    }

    GpuBufferSlice instances() {
        return instanceCount == 0 ? new GpuBufferSlice(null, 0L, 0L)
            : buffer.slice(0L, (long) instanceCount * INSTANCE_BYTES);
    }

    GpuBufferSlice commands(int first, int size) {
        return buffer.slice((long) instanceCount * INSTANCE_BYTES + (long) first * CommandList.BYTES,
            (long) size * CommandList.BYTES);
    }

    private void write(int start, int ints) {
        int bytes = Math.multiplyExact(ints, Integer.BYTES);
        long offset = (long) start * Integer.BYTES;
        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(offset, bytes),
            MemoryUtil.memByteBuffer(MemoryUtil.memAddress0(staging) + offset, bytes));
    }

    static int capacityFor(long bytes) {
        return Math.toIntExact(Math.max(MIN_BUFFER_BYTES, Long.highestOneBit(Math.max(1L, bytes - 1)) * 2));
    }

    @Override
    public void close() {
        valid = false;
        closeBuffer();
        if (staging != null) {
            MemoryUtil.memFree(staging);
            staging = null;
        }
        Arrays.fill(sections, null);
        Arrays.fill(meshes, null);
        dispatcher = null;
        view = null;
        count = 0;
        instanceCount = 0;
    }

    private void closeBuffer() {
        if (buffer != null) {
            buffer.close();
            buffer = null;
        }
    }
}
