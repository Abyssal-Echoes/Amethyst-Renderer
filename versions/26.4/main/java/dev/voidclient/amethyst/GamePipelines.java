package dev.voidclient.amethyst;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.EntityRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.LineRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.TerrainRenderPipelineVariant;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;

/** The game's render pipelines and how they are compiled, which differs between game versions. */
public final class GamePipelines {
    /** Layouts by their formats: the colors, then the depth or null. */
    private static final Map<List<GpuFormat>, RenderPassLayout> LAYOUTS = new ConcurrentHashMap<>();
    private static final Map<List<GpuFormat>, RenderPassLayout> DEPTH_LAYOUTS = new ConcurrentHashMap<>();

    private GamePipelines() {}

    /** The layout of a pass with these attachments; {@code depth} is null without a depth buffer. */
    static RenderPassLayout layout(GpuFormat depth, GpuFormat... colors) {
        var formats = new ArrayList<>(Arrays.asList(colors));
        if (depth != null) {
            formats.add(depth);
        }
        return (depth == null ? LAYOUTS : DEPTH_LAYOUTS).computeIfAbsent(formats, key -> {
            var builder = RenderPassLayout.builder("Amethyst");
            var pass = builder.withSubpass("Main");
            for (var color : colors) {
                pass.withColorAttachment(builder.withAttachment(color));
            }
            if (depth != null) {
                pass.withDepthAttachment(builder.withAttachment(depth));
            }
            return builder.build();
        });
    }

    static ColorTargetState target(Optional<BlendFunction> blend, GpuFormat format, int writeMask) {
        return new ColorTargetState(blend, writeMask);
    }

    /** The compiled pipeline for a pass that is open, or null when it did not compile. */
    public static CompiledRenderPipeline compiled(RenderPipeline pipeline, RenderPass pass) {
        return RenderSystem.getCompiledPipelineNullable(pipeline, pass.activeSubpass());
    }

    /** The compiled pipeline for passes with these attachments, or null; {@code depth} is null without a depth buffer. */
    static CompiledRenderPipeline compiled(RenderPipeline pipeline, GpuFormat depth, GpuFormat... colors) {
        return RenderSystem.getCompiledPipelineNullable(pipeline, layout(depth, colors).subpass(0));
    }

    /** Starts compiling a pipeline for passes with these attachments. */
    static CompletableFuture<CompiledRenderPipeline.Pending> compile(RenderPipeline pipeline, ShaderSource source,
            GpuFormat depth, GpuFormat... colors) {
        return RenderSystem.getPipelineBuilder().compilePipeline(pipeline, layout(depth, colors).subpass(0), source,
            Util.backgroundExecutor());
    }

    /** Opens a pass that draws over all of one picture. */
    public static RenderPass drawInto(Supplier<String> label, GpuTextureView picture) {
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(label,
            layout(null, picture.texture().getFormat()), picture, Optional.empty());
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
        return RenderPipelines.terrain(new RenderPipelines.TerrainParameters(TerrainRenderPipelineVariant.SOLID, false,
            false, true, false, null, false));
    }

    /** The game pipeline whose vertex layout a kind of draw has. */
    static RenderPipeline of(EntityDraws.Kind kind) {
        return switch (kind) {
            case WEATHER -> particle(ParticleRenderPipelineVariant.WEATHER);
            case PARTICLE -> particle(ParticleRenderPipelineVariant.OPAQUE);
            case PARTICLE_TRANSLUCENT -> particle(ParticleRenderPipelineVariant.TRANSLUCENT);
            case CELESTIAL -> RenderPipelines.sky(new RenderPipelines.SkyParameters(SkyRenderer.SkyElement.CELESTIAL));
            case BEACON -> RenderPipelines.beaconBeam(new RenderPipelines.BeaconBeamParameters(false, null));
            case BEACON_TRANSLUCENT -> RenderPipelines.beaconBeam(new RenderPipelines.BeaconBeamParameters(true, null));
            case GLINT -> RenderPipelines.GLINT;
            case EYES -> entity(EntityRenderPipelineVariant.EYES);
            case CLOUDS -> RenderPipelines.clouds(new RenderPipelines.CloudParameters(true));
            case DAMAGED -> RenderPipelines.crumbling(null);
            // Outlines are partly see-through; opaque lines blend the same.
            case LINES -> RenderPipelines.lines(new RenderPipelines.LinesParameters(LineRenderPipelineVariant.TRANSLUCENT,
                null));
            case TRANSLUCENT, COPLANAR_MARKING -> entity(EntityRenderPipelineVariant.TRANSLUCENT);
            default -> entity(EntityRenderPipelineVariant.SOLID);
        };
    }

    private static RenderPipeline particle(ParticleRenderPipelineVariant variant) {
        return RenderPipelines.particle(new RenderPipelines.ParticleParameters(variant, null));
    }

    private static RenderPipeline entity(EntityRenderPipelineVariant variant) {
        return RenderPipelines.entity(new RenderPipelines.EntityParameters(variant, null));
    }

    /**
     * The name of a game pipeline, by which {@link EntityDraws} tells what it draws. This version puts "entity_" in
     * front of effects such as eyes, which have programs of their own or none.
     */
    static String name(RenderPipeline pipeline) {
        String path = pipeline.getLocation().getPath();
        return switch (path) {
            case "pipeline/entity_eyes" -> "pipeline/eyes";
            case "pipeline/entity_breeze_wind" -> "pipeline/breeze_wind";
            case "pipeline/entity_energy_swirl" -> "pipeline/energy_swirl";
            case "pipeline/entity_end_crystal_beam" -> "pipeline/end_crystal_beam";
            case "pipeline/entity_wolf_armor_cracks" -> "pipeline/armor_translucent";
            case "pipeline/lines_solid" -> "pipeline/lines";
            default -> path;
        };
    }

    /** The ordinary pipeline identifies the model/material even while vanilla uses an OIT pass. */
    static RenderPipeline base(PreparedRenderType type) {
        return type.pipelineProvider().apply(null);
    }

    static EntityDraws.OitDraw oitDraw(PreparedRenderType type, RenderPipeline pipeline) {
        var provider = type.pipelineProvider();
        if (pipeline == provider.apply(null)) return EntityDraws.OitDraw.NONE;
        if (pipeline == provider.apply(net.minecraft.client.renderer.oit.OitStage.ACCUMULATE)) {
            return EntityDraws.OitDraw.COLOR;
        }
        if (pipeline == provider.apply(net.minecraft.client.renderer.oit.OitStage.DEPTH_BOUNDS)
                || pipeline == provider.apply(net.minecraft.client.renderer.oit.OitStage.TRANSMITTANCE)) {
            return EntityDraws.OitDraw.PREPARATION;
        }
        return EntityDraws.OitDraw.NONE;
    }

    /** Whether a render type draws with this pipeline into the game's own image, not into its blending passes. */
    static boolean drawsMain(PreparedRenderType type, RenderPipeline pipeline) {
        return pipeline == type.pipelineProvider().apply(null);
    }

    /** This version's render types always draw to the whole screen. */
    static void scissor(RenderPass pass, PreparedRenderType type) {}
}
