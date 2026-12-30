package dev.voidclient.amethyst;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import dev.voidclient.amethyst.mixin.VulkanDeviceAccessor;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.resources.Identifier;

/**
 * The game's render pipelines and how they are compiled, which differs between game versions. Here passes take a
 * pipeline itself, and the device keeps what it was compiled to.
 */
public final class GamePipelines {
    /** The matrix and atlas size of the batched terrain, which later game versions have themselves. */
    static final BindGroupLayout TERRAIN_INFO = BindGroupLayout.builder()
        .withUniform("TerrainUniform", UniformType.UNIFORM_BUFFER).build();

    record Pending(RenderPipeline pipeline, VulkanRenderPipeline compiled) {}

    private GamePipelines() {}

    static ColorTargetState target(Optional<BlendFunction> blend, GpuFormat format, int writeMask) {
        return new ColorTargetState(blend, format, writeMask);
    }

    /** The pipeline, or null when it did not compile. */
    public static RenderPipeline compiled(RenderPipeline pipeline, RenderPass pass) {
        return RenderSystem.getDevice().precompilePipeline(pipeline).isValid() ? pipeline : null;
    }

    /** The pipeline for passes with these attachments, or null; {@code depth} is null without a depth buffer. */
    static RenderPipeline compiled(RenderPipeline pipeline, GpuFormat depth, GpuFormat... colors) {
        return compiled(pipeline, null);
    }

    /** Starts compiling a pipeline for passes with these attachments. */
    static CompletableFuture<Pending> compile(RenderPipeline pipeline, ShaderSource source, GpuFormat depth,
            GpuFormat... colors) {
        var device = Objects.requireNonNull(PackStorage.vulkan(), "Shader packs need Vulkan");
        return CompletableFuture.supplyAsync(() -> new Pending(pipeline, Programs.compile(device, pipeline, source)),
            VulkanCompilers.executor());
    }

    /** The finished pipeline of {@link #compile}, or null when it did not compile. */
    static RenderPipeline finish(Pending pending) {
        if (!pending.compiled.isValid()) {
            return null;
        }
        ((VulkanDeviceAccessor) (Object) pending.compiled.device()).amethyst$pipelines().put(pending.pipeline, pending.compiled);
        return pending.pipeline;
    }

    static void close(RenderPipeline pipeline) {
        var device = PackStorage.vulkan();
        var compiled = device == null ? null : ((VulkanDeviceAccessor) (Object) device).amethyst$pipelines().remove(pipeline);
        if (compiled != null && compiled.isValid()) {
            device.createCommandEncoder().queueForDestroy(compiled);
        }
    }

    /** Opens a pass that draws over all of one picture. */
    public static RenderPass drawInto(Supplier<String> label, GpuTextureView picture) {
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(label, picture, Optional.empty());
    }

    /** Draws what was submitted, into the open frame of the game's image. */
    static void drawFeatures(SubmitNodeStorage submits) {
        Minecraft.getInstance().gameRenderer.featureRenderDispatcher().renderAllFeatures(submits);
    }

    /** Declares a texture that programs of a pipeline read. */
    static BindGroupLayout.Builder sampler(BindGroupLayout.Builder layout, String name) {
        return layout.withSampler(name);
    }

    public static void texture(RenderPass pass, String name, GpuTextureView view, GpuSampler sampler) {
        pass.bindTexture(name, view, sampler);
    }

    static List<VertexFormat> vertexFormats(RenderPipeline pipeline) {
        return Arrays.stream(pipeline.getVertexFormatBindings()).filter(Objects::nonNull).toList();
    }

    /** How a pipeline of the game blends its first output. */
    static Optional<BlendFunction> blending(RenderPipeline pipeline) {
        var states = pipeline.getColorTargetStates();
        return states.length == 0 || states[0] == null ? Optional.empty() : states[0].blendFunction();
    }

    /** Makes sure the game's index buffer for quads has this many indices, before a pass uses it. */
    static void reserveQuads(int indices) {
        RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(indices);
    }

    /** Programs by their name and stage. */
    static ShaderSource source(BiFunction<Identifier, ShaderType, String> programs) {
        return programs::apply;
    }

    /** The pipeline of solid terrain, with the vertex layout {@link TerrainBatches} draws. */
    public static RenderPipeline terrain() {
        return TerrainVertices.PIPELINES[0];
    }

    /** The game pipeline whose vertex layout a kind of draw has. */
    static RenderPipeline of(EntityDraws.Kind kind) {
        return switch (kind) {
            case WEATHER -> RenderPipelines.WEATHER_DEPTH_WRITE;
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
        return EntityDraws.OitDraw.NONE; // Classic transparency only on this version.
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
