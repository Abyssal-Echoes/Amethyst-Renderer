package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * Fades from the last picture before a shader pack switch to the new pack's. Packs build their sky, clouds and light
 * up over many frames from empty buffers: Photon starts with a black sky and takes about thirty frames to brighten,
 * which showed as a black flash at every switch.
 */
final class PackFade {
    /** Frames and time the old picture stays whole, then those after which it is gone. The slower of the two counts. */
    private static final int HOLD_FRAMES = 14, FRAMES = 44;
    private static final double HOLD_SECONDS = 0.1, SECONDS = 0.4;
    /** Slow frames must not keep a still picture on screen. */
    private static final double MAX_SECONDS = 0.8;
    static final Identifier SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer", "core/pack_fade");
    static final String FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require
        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            mat4 TextureMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
        };
        uniform sampler2D Source;
        layout(location = 0) in vec2 uv;
        layout(location = 0) out vec4 color;
        void main() {
            color = vec4(textureLod(Source, uv, 0.0).rgb, ColorModulator.a);
        }
        """;

    private static GpuTexture held;
    private static GpuTextureView heldView;
    private static boolean wanted, filled;
    /** Frames drawn since the switch, or -1 while there was none. */
    private static int age = -1;
    private static long started;

    private PackFade() {}

    /** A switch is coming: keep each finished picture from now on. Returns whether there is one already. */
    static boolean prepare() {
        wanted = true;
        return filled;
    }

    /** The new pack draws from this frame on. */
    static void begin() {
        wanted = false;
        if (filled) {
            age = 0;
            started = System.nanoTime();
        }
    }

    /** No switch is coming any more. A fade under way goes on. */
    static void idle() {
        if (wanted) cancel();
    }

    static void cancel() {
        wanted = false;
        filled = false;
        age = -1;
        if (heldView != null) heldView.close();
        if (held != null) held.close();
        held = null;
        heldView = null;
    }

    /** How much of the old picture shows. */
    static float strength(int frames, double seconds) {
        if (seconds >= MAX_SECONDS) return 0.0F;
        double progress = Math.min((frames - HOLD_FRAMES) / (double) (FRAMES - HOLD_FRAMES),
            (seconds - HOLD_SECONDS) / (SECONDS - HOLD_SECONDS));
        double left = 1.0 - Math.clamp(progress, 0.0, 1.0);
        return (float) (left * left * (3.0 - 2.0 * left));
    }

    /** Called when the world, hand and pack are drawn, before the HUD. */
    static void frame() {
        if (!wanted && age < 0) return;
        var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        var color = main.getColorTexture();
        if (color == null) return;
        if (age < 0) {
            keep(color);
            return;
        }
        float strength = strength(age++, (System.nanoTime() - started) / 1e9);
        var pipeline = strength <= 0.0F ? null : GamePipelines.compiled(pipeline(color), null, color.getFormat());
        if (pipeline == null) {
            cancel();
            return;
        }
        var transform = RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f(),
            new Vector4f(1.0F, 1.0F, 1.0F, strength));
        var descriptor = RenderPassDescriptor.builder(() -> "Amethyst shader pack fade")
            .withColorAttachment(main.getColorTextureView(), Optional.empty());
        try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(descriptor.build())) {
            pass.setPipeline(pipeline);
            pass.setUniform("DynamicTransforms", transform);
            pass.setUniform("Source", heldView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.draw(3, 1, 0, 0);
        }
    }

    private static void keep(GpuTexture color) {
        int width = color.getWidth(0), height = color.getHeight(0);
        if (held == null || held.getWidth(0) != width || held.getHeight(0) != height
                || held.getFormat() != color.getFormat()) {
            cancel();
            wanted = true;
            held = RenderSystem.getDevice().createTexture(() -> "Amethyst picture before a shader pack",
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, color.getFormat(), width, height, 1, 1);
            heldView = RenderSystem.getDevice().createTextureView(held);
        }
        RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(color, held, 0, 0, 0, 0, 0, width, height);
        filled = true;
    }

    private static RenderPipeline pipeline;

    private static RenderPipeline pipeline(GpuTexture color) {
        if (pipeline == null) {
            pipeline = RenderPipeline.builder()
                .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                .withBindGroupLayout(BindGroupLayout.builder()
                    .withUniform("Source", UniformType.COMBINED_IMAGE_SAMPLER).build())
                .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer", "pipeline/pack_fade"))
                .withVertexShader(SHADER)
                .withFragmentShader(SHADER)
                .withColorTargetState(GamePipelines.target(Optional.of(BlendFunction.TRANSLUCENT), color.getFormat(),
                    ColorTargetState.WRITE_ALL))
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withCull(false)
                .build();
        }
        return pipeline;
    }
}
