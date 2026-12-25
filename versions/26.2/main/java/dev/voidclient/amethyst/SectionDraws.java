package dev.voidclient.amethyst;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;

/** This frame's terrain as batches. The game of this version only knows draws of one section. */
public final class SectionDraws {
    /** The terrain of the frame being drawn, or null when the game draws it itself. */
    public static DrawIndirect frame;
    /** What is drawn right after the solid terrain. */
    public static Runnable afterSolid;

    private SectionDraws() {}

    /** Draws of several sections from one pair of buffers. */
    public record GpuMultiDrawIndexedIndirect(GpuBufferSlice vertexBuffer, GpuBufferSlice indexBuffer, IndexType indexType,
            GpuBufferSlice indirectCommandBuffer, int drawCount) {}

    public record DrawIndirect(GpuBufferSlice transform, EnumMap<ChunkSectionLayer, List<GpuMultiDrawIndexedIndirect>> draws,
            int maxIndices, GpuBufferSlice instances) {
        /** Draws a group of layers into the target the game draws it into. */
        public void draw(ChunkSectionLayerGroup group, GpuSampler sampler) {
            var target = group.outputTarget();
            var atlas = GameTextures.blocks();
            if (target == null || atlas == null) {
                return;
            }
            var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "Amethyst terrain " + group.label(), target.getColorTextureView(), Optional.empty(),
                    target.getDepthTextureView(), OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("TerrainUniform", transform);
                pass.bindTexture("Sampler0", atlas, sampler);
                pass.bindTexture("Sampler2", Minecraft.getInstance().gameRenderer.lightmap(), linear);
                for (var layer : group.layers()) {
                    var pipeline = GamePipelines.compiled(TerrainVertices.PIPELINES[layer.ordinal()], pass);
                    if (pipeline != null) {
                        pass.setPipeline(pipeline);
                        TerrainBatches.redraw(pass, layer);
                    }
                }
            }
        }
    }
}
