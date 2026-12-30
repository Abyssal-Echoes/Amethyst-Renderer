package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender.DrawIndirect;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender.GpuMultiDrawIndexedIndirect;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.util.profiling.Profiler;
import org.joml.Matrix4fc;

/** Builds Vulkan indirect draw lists from the game's baked block geometry. */
public final class TerrainBatches implements AutoCloseable {
    private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();

    /** Read by the frame capture mod to explain slow frames. Render thread only. */
    private static long rebuilds;
    /** For the debug screen: sections, multi-draw calls and draw commands in the last rebuilt list. */
    private static volatile int lastSections;
    private static volatile int lastMultiDraws;
    private static volatile int lastCommands;

    private final TerrainDrawCache cache = new TerrainDrawCache();
    private final List<List<Batch>> batches = new ArrayList<>();
    private final ArrayList<CommandList> spareLists = new ArrayList<>();
    private int[] instances = new int[1024 * TerrainVertices.INSTANCE_INTS];
    private EnumMap<ChunkSectionLayer, List<GpuMultiDrawIndexedIndirect>> draws;
    /** The batches of the level being drawn, for passes such as shader pack shadows that draw terrain again. */
    private static volatile TerrainBatches current;
    private TerrainBatches shadows;
    private final List<RenderSection> casters = new ArrayList<>();
    private ViewArea casterArea;
    private SectionPos casterCenter;
    private int casterRadius;
    private int largestSharedIndexCount;

    private record Batch(GpuBuffer vertices, GpuBuffer indices, IndexType indexType, CommandList commands) {
        boolean matches(GpuBuffer vertices, GpuBuffer indices, IndexType indexType) {
            return this.vertices == vertices && this.indices == indices && this.indexType == indexType;
        }
    }

    public TerrainBatches() {
        for (int i = 0; i < LAYERS.length; i++) {
            batches.add(new ArrayList<>());
        }
    }

    public static boolean isVulkan() {
        var device = RenderSystem.tryGetDevice();
        return device != null && "Vulkan".equalsIgnoreCase(device.getDeviceInfo().backendName());
    }

    public static long rebuilds() {
        return rebuilds;
    }

    /** One line for the F3 screen. */
    public static String debugLine() {
        if (!isVulkan()) {
            return "Terrain: OpenGL, batching is off";
        }
        return String.format(Locale.ROOT, "Terrain: %d sections, %d draws, %d cmds%s",
            lastSections, lastMultiDraws, lastCommands, DirectionalTerrain.ENABLED ? ", culled" : "");
    }

    /** Called before a mesh's allocation moves. Uploads for meshes outside the draw list leave it intact. */
    public static void beforeUpload(Object mesh) {
        if (!(mesh instanceof TerrainMesh terrain) || terrain.amethyst$invalidate()) {
            TerrainDrawCache.invalidateTerrainUploads();
        }
    }

    public ChunkSectionsToRender prepare(SectionRenderDispatcher dispatcher,
            List<RenderSection> visible, ViewArea area, TextureManager textures, Matrix4fc transform,
            boolean preserveTranslucencyOrder, long fadeMillis, DirectionalTerrain.View view) {
        var atlas = GameTextures.blocks();
        var terrain = RenderSystem.getDynamicUniforms()
            .writeTerrainTransform(transform, atlas.getWidth(0), atlas.getHeight(0));
        long now = Util.getMillis();
        current = this;
        prepareShadowCasters(dispatcher, area, ShaderPacks.shadowRadius(), now);
        if (!cache.reuse(dispatcher, visible, preserveTranslucencyOrder, fadeMillis, view, now)) {
            var profiler = Profiler.get();
            profiler.push("terrainDrawList");
            rebuild(dispatcher, visible, preserveTranslucencyOrder, fadeMillis, view, now);
            profiler.pop();
        }
        return new DrawIndirect(terrain, draws, largestSharedIndexCount, cache.instances());
    }

    /** A camera turn must not remove the faces or sections that cast shadows onto visible blocks.
     * Reuse the game's resident meshes. No chunk loads or section builds are requested here.
     */
    private void prepareShadowCasters(SectionRenderDispatcher dispatcher, ViewArea area, int radius, long now) {
        if (area == null || radius <= 0) {
            releaseShadows();
            return;
        }
        if (shadows == null) shadows = new TerrainBatches();
        var center = area.getCameraSectionPos();
        radius = Math.min(radius, area.getViewDistance());
        if (area != casterArea || !center.equals(casterCenter) || radius != casterRadius) {
            casters.clear();
            var origin = new BlockPos.MutableBlockPos();
            int minY = Math.max(area.minSectionY(), center.y() - radius);
            int maxY = Math.min(area.maxSectionY(), center.y() + radius + 1);
            for (int z = center.z() - radius; z <= center.z() + radius; z++) {
                for (int x = center.x() - radius; x <= center.x() + radius; x++) {
                    for (int y = minY; y < maxY; y++) {
                        origin.set(x << 4, y << 4, z << 4);
                        var section = area.getRenderSectionAt(origin);
                        if (section != null && section.getRenderOrigin().equals(origin)) casters.add(section);
                    }
                }
            }
            casterArea = area;
            casterCenter = center;
            casterRadius = radius;
        }
        // The separate cache checks section positions, mesh replacements and upload revisions.
        // In particular, never reuse the camera's directional face mask for the light.
        if (!shadows.cache.reuse(dispatcher, casters, false, 0, null, now)) {
            shadows.rebuild(dispatcher, casters, false, 0, null, now);
        }
    }

    private void releaseShadows() {
        if (shadows == null) return;
        shadows.close();
        shadows = null;
        casters.clear();
        casterArea = null;
        casterCenter = null;
    }

    private void rebuild(SectionRenderDispatcher dispatcher, List<RenderSection> visible,
            boolean preserveTranslucencyOrder, long fadeMillis, DirectionalTerrain.View view, long now) {
        if (current == this) rebuilds++;
        draws = null;
        largestSharedIndexCount = 0;
        recycleBatches();
        cache.begin(dispatcher, visible.size(), preserveTranslucencyOrder, fadeMillis, view);
        int instanceCount = 0;
        int sections = 0;
        // Worker threads may replace meshes at any time, but only free their allocations while holding this lock.
        dispatcher.lock();
        try {
            for (int i = 0; i < visible.size(); i++) {
                var section = visible.get(i);
                long position = section.getSectionNode();
                var mesh = section.getSectionMesh();
                var terrainMesh = mesh instanceof TerrainMesh value ? value : null;
                if (terrainMesh != null) {
                    terrainMesh.amethyst$track();
                }
                int instance = -1;
                int firstInstance = instanceCount;
                float visibility = 1.0F;
                int culled = 0;
                for (var layer : LAYERS) {
                    var slot = terrainMesh == null ? null : terrainMesh.amethyst$slot(layer);
                    if (slot == null) slot = findSlot(dispatcher, mesh, terrainMesh, layer);
                    if (slot == null || slot == TerrainMesh.Slot.EMPTY) {
                        continue;
                    }
                    if (instance < 0 || TerrainVertices.INSTANCE_PER_LAYER) {
                        var origin = section.getRenderOrigin();
                        if (instance < 0) {
                            visibility = section.getVisibility(now, fadeMillis);
                            culled = view == null ? 0
                                : view.culledFaces(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
                        }
                        instance = instanceCount++;
                        putInstance(instance, origin.getX(), origin.getY(), origin.getZ(), visibility, slot);
                    }
                    var commands = selectBatch(batches.get(layer.ordinal()),
                        layer.translucent() && preserveTranslucencyOrder, slot.vertices(), slot.indices(),
                        slot.indexType()).commands;
                    int skip = culled & slot.faceMask();
                    if (skip != 0) {
                        largestSharedIndexCount = Math.max(largestSharedIndexCount,
                            commands.addVisibleRanges(slot.ranges(), skip, TerrainVertices.baseVertex(slot), instance));
                    } else {
                        commands.add(slot.indexCount(), slot.firstIndex(), TerrainVertices.baseVertex(slot), instance);
                        if (slot.indices() == null) {
                            largestSharedIndexCount = Math.max(largestSharedIndexCount, slot.indexCount());
                        }
                    }
                }
                if (instanceCount > firstInstance) sections++;
                cache.record(i, section, position, mesh, firstInstance, instanceCount - firstInstance, visibility);
            }
        } finally {
            dispatcher.unlock();
        }
        upload(instanceCount, preserveTranslucencyOrder);
        if (current == this) lastSections = sections;
        if (largestSharedIndexCount > 0) {
            GamePipelines.reserveQuads(largestSharedIndexCount);
        }
    }

    private void upload(int instanceCount, boolean preserveTranslucencyOrder) {
        int commandCount = 0;
        for (var layerBatches : batches) {
            for (var batch : layerBatches) {
                commandCount += batch.commands.size();
            }
        }
        if (current == this) lastCommands = commandCount;
        var staging = cache.stage(instanceCount, commandCount);
        staging.put(instances, 0, instanceCount * TerrainVertices.INSTANCE_INTS);
        for (var layer : LAYERS) {
            boolean reversed = layer.translucent() && preserveTranslucencyOrder;
            var layerBatches = batches.get(layer.ordinal());
            if (reversed) {
                Collections.reverse(layerBatches);
            }
            for (var batch : layerBatches) {
                batch.commands.writeTo(staging, reversed);
            }
        }
        cache.upload();

        var result = new EnumMap<ChunkSectionLayer, List<GpuMultiDrawIndexedIndirect>>(ChunkSectionLayer.class);
        int first = 0;
        int multiDraws = 0;
        for (var layer : LAYERS) {
            var layerBatches = batches.get(layer.ordinal());
            var layerDraws = new ArrayList<GpuMultiDrawIndexedIndirect>(layerBatches.size());
            for (var batch : layerBatches) {
                int size = batch.commands.size();
                if (size > 0) {
                    layerDraws.add(new GpuMultiDrawIndexedIndirect(batch.vertices.slice(),
                        batch.indices == null ? null : batch.indices.slice(), batch.indexType,
                        cache.commands(first, size), size));
                    first += size;
                }
            }
            result.put(layer, layerDraws);
            multiDraws += layerDraws.size();
        }
        if (current == this) lastMultiDraws = multiDraws;
        draws = result;
    }

    /**
     * Whether a section can be drawn: built, and every layer with geometry uploaded to the shared buffers. A mesh is
     * set as soon as it is built and uploaded later; until then the section draws nothing.
     */
    static boolean uploaded(SectionRenderDispatcher dispatcher, SectionMesh mesh) {
        if (mesh == null || mesh == CompiledSectionMesh.UNCOMPILED) {
            return false;
        }
        // Worker threads upload and free allocations while holding this lock, as for the draw list.
        dispatcher.lock();
        try {
            for (var layer : LAYERS) {
                var draw = mesh.getSectionDraw(layer);
                if (draw == null || draw.indexCount() == 0) {
                    continue;
                }
                var slice = dispatcher.getRenderSectionSlice(mesh, layer);
                if (slice == null || draw.hasCustomIndexBuffer() && slice.indexBuffer() == null) {
                    return false;
                }
            }
            return true;
        } finally {
            dispatcher.unlock();
        }
    }

    private static TerrainMesh.Slot findSlot(SectionRenderDispatcher dispatcher, SectionMesh mesh,
            TerrainMesh terrainMesh, ChunkSectionLayer layer) {
        var draw = mesh.getSectionDraw(layer);
        if (draw == null || draw.indexCount() == 0) {
            if (terrainMesh != null) terrainMesh.amethyst$setSlot(layer, TerrainMesh.Slot.EMPTY);
            return null;
        }
        var slice = dispatcher.getRenderSectionSlice(mesh, layer);
        boolean custom = draw.hasCustomIndexBuffer();
        if (slice == null || (custom && slice.indexBuffer() == null)) {
            return null;
        }
        int[] ranges = custom || terrainMesh == null ? null : terrainMesh.amethyst$ranges(layer);
        var slot = new TerrainMesh.Slot(slice.vertexBuffer(), custom ? slice.indexBuffer() : null,
            custom ? Math.toIntExact(slice.indexBufferOffset() / draw.indexType().bytes) : 0,
            Math.toIntExact(slice.vertexBufferOffset() / TerrainVertices.unit(layer)), draw.indexCount(),
            custom ? draw.indexType() : null, ranges, CommandList.faceMask(ranges));
        if (terrainMesh != null) {
            terrainMesh.amethyst$setSlot(layer, slot);
        }
        return slot;
    }

    private Batch selectBatch(List<Batch> layerBatches, boolean ordered,
            GpuBuffer vertices, GpuBuffer indices, IndexType type) {
        // Ordered layers may only extend the newest batch, so sections keep their relative order.
        int end = ordered ? Math.max(0, layerBatches.size() - 1) : 0;
        for (int i = layerBatches.size() - 1; i >= end; i--) {
            var batch = layerBatches.get(i);
            if (batch.matches(vertices, indices, type)) {
                return batch;
            }
        }
        var batch = new Batch(vertices, indices, type,
            spareLists.isEmpty() ? new CommandList() : spareLists.removeLast());
        layerBatches.add(batch);
        return batch;
    }

    private void putInstance(int instance, int x, int y, int z, float visibility, TerrainMesh.Slot slot) {
        int offset = instance * TerrainVertices.INSTANCE_INTS;
        if (offset == instances.length) {
            instances = Arrays.copyOf(instances, instances.length * 2);
        }
        instances[offset] = x;
        instances[offset + 1] = y;
        instances[offset + 2] = z;
        instances[offset + 3] = Float.floatToRawIntBits(visibility);
        TerrainVertices.putSource(instances, offset, slot);
    }

    private void recycleBatches() {
        for (var layerBatches : batches) {
            for (var batch : layerBatches) {
                batch.commands.clear();
                spareLists.add(batch.commands);
            }
            layerBatches.clear();
        }
    }

    /**
     * Draws this frame's solid and cut-out terrain again with the pipeline already set on the pass, which must
     * take the terrain's vertex layout. Returns false when there is nothing to draw.
     */
    static boolean redrawOpaque(RenderPass pass) {
        return redraw(pass, ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT);
    }

    /** Draws this frame's translucent terrain again, far to near, like {@link #redrawOpaque}. */
    static boolean redrawTranslucent(RenderPass pass) {
        return redraw(pass, ChunkSectionLayer.TRANSLUCENT);
    }

    /** Draws layers of this frame's terrain again, like {@link #redrawOpaque}. */
    static boolean redraw(RenderPass pass, ChunkSectionLayer... drawn) {
        return drawLayers(current, pass, drawn);
    }

    static boolean redrawShadow(RenderPass pass, ChunkSectionLayer... drawn) {
        var batches = current;
        return drawLayers(batches != null && batches.shadows != null && !batches.casters.isEmpty()
            ? batches.shadows : batches, pass, drawn);
    }

    private static boolean drawLayers(TerrainBatches batches, RenderPass pass,
            ChunkSectionLayer[] drawn) {
        var layers = batches == null ? null : batches.draws;
        if (layers == null) {
            return false;
        }
        var sequential = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        int limit = RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount();
        boolean drew = false;
        for (var layer : drawn) {
            var list = layers.get(layer);
            if (list == null || list.isEmpty()) {
                continue;
            }
            if (batches.cache.instances().buffer().isClosed()) {
                return drew;
            }
            TerrainVertices.bindInstances(pass, batches.cache.instances());
            for (var draw : list) {
                // A section buffer can grow, and its old buffer be freed, after the game drew this frame's terrain
                // and before a pack draws it again (for its shadow map, say): those draws wait for the next frame.
                if (draw.drawCount() <= 0 || draw.vertexBuffer().buffer().isClosed()
                        || draw.indexBuffer() != null && draw.indexBuffer().buffer().isClosed()
                        || draw.indirectCommandBuffer().buffer().isClosed()) {
                    continue;
                }
                TerrainVertices.bindVertices(pass, draw.vertexBuffer());
                if (draw.indexBuffer() == null) {
                    pass.setIndexBuffer(sequential.getBuffer(batches.largestSharedIndexCount), sequential.type());
                } else {
                    pass.setIndexBuffer(draw.indexBuffer().buffer(), draw.indexType());
                }
                var commands = draw.indirectCommandBuffer();
                long offset = commands.offset();
                for (int left = draw.drawCount(); left > 0; ) {
                    int count = Math.min(left, limit);
                    long bytes = (long) count * CommandList.BYTES;
                    pass.drawIndexedIndirect(commands.buffer().slice(offset, bytes), count);
                    offset += bytes;
                    left -= count;
                }
                drew = true;
            }
        }
        return drew;
    }

    @Override
    public void close() {
        releaseShadows();
        if (current == this) {
            current = null;
        }
        draws = null;
        recycleBatches();
        spareLists.clear();
        cache.close();
    }
}
