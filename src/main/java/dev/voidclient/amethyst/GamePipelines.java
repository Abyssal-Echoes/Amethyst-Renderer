package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;

/** The game's render pipelines and how they are compiled, which differs between game versions. */
public final class GamePipelines {
    private GamePipelines() {}

    static ColorTargetState target(Optional<BlendFunction> blend, GpuFormat format, int writeMask) {
        return new ColorTargetState(blend, format, writeMask);
    }

    /** The compiled pipeline for a pass that is open, or null when it did not compile. */
    public static CompiledRenderPipeline compiled(RenderPipeline pipeline, RenderPass pass) {
        return RenderSystem.getCompiledPipelineNullable(pipeline);
    }

    /** The compiled pipeline for passes with these attachments, or null; {@code depth} is null without a depth buffer. */
    static CompiledRenderPipeline compiled(RenderPipeline pipeline, GpuFormat depth, GpuFormat... colors) {
        return RenderSystem.getCompiledPipelineNullable(pipeline);
    }

    /** Starts compiling a pipeline for passes with these attachments. */
    static CompletableFuture<CompiledRenderPipeline.Pending> compile(RenderPipeline pipeline, ShaderSource source,
            GpuFormat depth, GpuFormat... colors) {
        return RenderSystem.getDevice().compilePipeline(pipeline, source, Util.backgroundExecutor());
    }

    /** Opens a pass that draws over all of one picture. */
    public static RenderPass drawInto(Supplier<String> label, GpuTextureView picture) {
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(label, picture, Optional.empty());
    }

    /** Draws what was submitted, into the open frame of the game's image. */
    static void drawFeatures(SubmitNodeStorage submits) {
        var renderer = Minecraft.getInstance().gameRenderer;
        try (var frame = renderer.featureRenderDispatcher().prepareFrame(submits);
                var pass = drawInto(() -> "Amethyst submits", renderer.mainRenderTarget().getColorTextureView())) {
            FeatureRenderDispatcher.renderAllFeatures(pass, frame);
        }
    }

    /** Declares a texture that programs of a pipeline read. */
    static BindGroupLayout.Builder sampler(BindGroupLayout.Builder layout, String name) {
        return layout.withUniform(name, UniformType.COMBINED_IMAGE_SAMPLER);
    }

    public static void texture(RenderPass pass, String name, GpuTextureView view, GpuSampler sampler) {
        pass.setUniform(name, view, sampler);
    }

    static List<VertexFormat> vertexFormats(RenderPipeline pipeline) {
        return pipeline.getVertexFormatBindings();
    }

    /** How a pipeline of the game blends its first output. */
    static Optional<BlendFunction> blending(RenderPipeline pipeline) {
        var states = pipeline.getColorTargetStates();
        return states.isEmpty() ? Optional.empty() : states.getFirst().blendFunction();
    }

    /** Makes sure the game's index buffer for quads has this many indices, before a pass uses it. */
    static void reserveQuads(int indices) {
        RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(indices);
    }

    /** Programs that need no includes, by their name and stage. */
    static ShaderSource source(BiFunction<Identifier, ShaderType, String> programs) {
        return new ShaderSource() {
            @Override public String getShader(Identifier id, ShaderType type) { return programs.apply(id, type); }
            @Override public CachedIncludeSource getInclude(Identifier id) { return null; }
            @Override public void close() {}
        };
    }

    /** The finished pipeline of {@link #compile}, or null when it did not compile. */
    static CompiledRenderPipeline finish(CompiledRenderPipeline.Pending pending) {
        return pending.finishCompile();
    }

    static void close(CompiledRenderPipeline pipeline) {
        pipeline.close();
    }

    /** The pipeline of solid terrain, with the vertex layout {@link TerrainBatches} draws. */
    public static RenderPipeline terrain() {
        return RenderPipelines.SOLID_TERRAIN_MULTIDRAW;
    }

    /** The game pipeline whose vertex layout a kind of draw has. */
    static RenderPipeline of(EntityDraws.Kind kind) {
        return switch (kind) {
            case WEATHER -> RenderPipelines.WEATHER;
            case PARTICLE -> RenderPipelines.OPAQUE_PARTICLE;
            case PARTICLE_TRANSLUCENT -> RenderPipelines.TRANSLUCENT_PARTICLE;
            case CELESTIAL -> RenderPipelines.CELESTIAL;
            case BEACON -> RenderPipelines.BEACON_BEAM_OPAQUE;
            case BEACON_TRANSLUCENT -> RenderPipelines.BEACON_BEAM_TRANSLUCENT;
            case GLINT -> RenderPipelines.GLINT;
            case EYES -> RenderPipelines.EYES;
            case CLOUDS -> RenderPipelines.CLOUDS;
            case DAMAGED -> RenderPipelines.CRUMBLING;
            // Outlines are partly see-through; opaque lines blend the same.
            case LINES -> RenderPipelines.LINES_TRANSLUCENT;
            case TRANSLUCENT, COPLANAR_MARKING -> RenderPipelines.ENTITY_TRANSLUCENT;
            default -> RenderPipelines.ENTITY_SOLID;
        };
    }

    /** The name of a game pipeline, by which {@link EntityDraws} tells what it draws. */
    static String name(RenderPipeline pipeline) {
        return pipeline.getLocation().getPath();
    }

    /** The ordinary pipeline identifies the model/material even while vanilla uses an OIT pass. */
    static RenderPipeline base(PreparedRenderType type) {
        return type.pipeline();
    }

    static EntityDraws.OitDraw oitDraw(PreparedRenderType type, RenderPipeline pipeline) {
        var set = type.oitPipelineSet();
        if (set == null || pipeline == type.pipeline()) return EntityDraws.OitDraw.NONE;
        if (pipeline == set.accumulatePipeline()) return EntityDraws.OitDraw.COLOR;
        if (pipeline == set.depthBoundsPipeline() || pipeline == set.transmittancePipeline()) {
            return EntityDraws.OitDraw.PREPARATION;
        }
        return EntityDraws.OitDraw.NONE;
    }

    /** Whether a render type draws with this pipeline into the game's own image, not into its blending passes. */
    static boolean drawsMain(PreparedRenderType type, RenderPipeline pipeline) {
        return pipeline == type.pipeline();
    }

    /** Limits the pass to the part of the screen a render type draws in. */
    static void scissor(RenderPass pass, PreparedRenderType type) {
        var scissor = type.scissorState();
        if (scissor.enabled()) {
            pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
        } else {
            pass.disableScissor();
        }
    }
}
