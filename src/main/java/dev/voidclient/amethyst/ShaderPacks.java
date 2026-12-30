package dev.voidclient.amethyst;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.slf4j.LoggerFactory;

/**
 * Runs the selected shader pack after the world is drawn and before the hand and the interface. A prepare pass
 * copies the world's color into {@code colortex0} and converts its reverse-Z depth into the OpenGL depth that
 * packs expect. Each program then draws a full-screen triangle into the color buffers named by its
 * DRAWBUFFERS comment, which are double-buffered so a program can read and write the same buffer, and
 * {@code final} draws into the game's own image.
 */
public final class ShaderPacks {
    /** Shader sources by pipeline id, handed to the game's shader compiler. */
    private static final Map<Identifier, String[]> SOURCES = new ConcurrentHashMap<>();
    private static final Path CONFIG = FabricLoader.getInstance().getConfigDir().resolve("amethyst-shaderpack.txt");
    /**
     * The hand's depth for depthtex0 where the game drew the hand. Iris squeezes the hand's depth toward the near
     * plane by MC_HAND_DEPTH, and packs tell the hand apart by it.
     */
    private static final String HAND_DEPTH_FRAGMENT = """
        uniform sampler2D MainDepth;
        varying vec2 texcoord;
        void main() {
            float raw = texture2D(MainDepth, texcoord).r;
            if (raw <= 0.0) {
                discard;
            }
            /* DRAWBUFFERS:0 */
            gl_FragData[0] = vec4(0.5 + 0.5 * MC_HAND_DEPTH * (1.0 - 2.0 * raw), 0.0, 0.0, 1.0);
        }
        """;

    /**
     * Puts the hand into the world's depth, nearest of all, so water and see-through things drawn after it stay
     * behind it, as when Iris draws the hand into its depth buffer before them.
     */
    private static final String HAND_OCCLUDE_FRAGMENT = """
        uniform sampler2D MainDepth;
        varying vec2 texcoord;
        void main() {
            if (texture2D(MainDepth, texcoord).r <= 0.0) {
                discard;
            }
            gl_FragDepth = 1.0;
            /* DRAWBUFFERS:0 */
            gl_FragData[0] = vec4(0.0);
        }
        """;

    /** The game's depth after the pack's water, as the pack's depthtex0. */
    private static final String REDEPTH_TEMPLATE = """
        uniform sampler2D MainDepth;
        uniform mat4 amethystLevelProjectionInverse;
        uniform mat4 gbufferProjection;
        varying vec2 texcoord;
        void main() {
            float raw = texture2D(MainDepth, texcoord).r;
            // The distant mesh uses its own reverse-Z scale. Reconstructing it with the near camera
            // creates a false wall at the vanilla far plane. Keep the opaque pass's depth there.
            #ifdef AMETHYST_AFTER_WATER
            if (raw <= %s) discard;
            #endif
            vec4 view = amethystLevelProjectionInverse * vec4(texcoord * 2.0 - 1.0, raw, 1.0);
            float depth = 1.0;
            if (abs(view.w) > 1.0e-9) {
                vec4 clip = gbufferProjection * vec4(view.xyz / view.w, 1.0);
                depth = clamp(clip.z / clip.w * 0.5 + 0.5, 0.0, 1.0);
            }
            /* DRAWBUFFERS:%s */
            vec4 value = vec4(raw <= 0.0 ? 1.0 : depth, 0.0, 0.0, 1.0);
            gl_FragData[0] = value;
            %s
        }
        """;
    private static final String REDEPTH_FRAGMENT = REDEPTH_TEMPLATE.formatted(HorizonView.DEPTH_SCALE, "0", "");
    // Both opaque snapshots contain the exact same conversion before translucent geometry.
    private static final String OPAQUE_DEPTH_FRAGMENT = REDEPTH_TEMPLATE.formatted(HorizonView.DEPTH_SCALE, "01",
        "gl_FragData[1] = value;");

    /** The opaque depth with that of distant terrain in it, for water programs that only know depthtex1. */
    private static final String WATER_FLOOR_FRAGMENT = """
        uniform sampler2D depthtex1;
        uniform sampler2D dhDepthTex1;
        uniform mat4 dhProjectionInverse;
        uniform mat4 gbufferProjection;
        varying vec2 texcoord;
        void main() {
            float depth = texture2D(depthtex1, texcoord).r;
            float distant = texture2D(dhDepthTex1, texcoord).r;
            if (depth >= 1.0 && distant < 1.0) {
                vec4 view = dhProjectionInverse * vec4(vec3(texcoord, distant) * 2.0 - 1.0, 1.0);
                vec4 clip = gbufferProjection * vec4(view.xyz / view.w, 1.0);
                depth = clamp(clip.z / clip.w * 0.5 + 0.5, 0.0, 1.0);
            }
            /* DRAWBUFFERS:0 */
            gl_FragData[0] = vec4(depth, 0.0, 0.0, 1.0);
        }
        """;
    private static final String PREPARE_FRAGMENT = """
        uniform sampler2D MainColor;
        uniform sampler2D MainDepth;
        uniform sampler2D MainDepthOpaque;
        uniform mat4 amethystLevelProjectionInverse;
        uniform mat4 gbufferProjection;
        varying vec2 texcoord;
        float convert(float raw) {
            vec4 view = amethystLevelProjectionInverse * vec4(texcoord * 2.0 - 1.0, raw, 1.0);
            float depth = 1.0;
            if (abs(view.w) > 1.0e-9) {
                vec4 clip = gbufferProjection * vec4(view.xyz / view.w, 1.0);
                depth = clamp(clip.z / clip.w * 0.5 + 0.5, 0.0, 1.0);
            }
            return raw <= 0.0 ? 1.0 : depth;
        }
        uniform vec3 fogColor;
        void main() {
            /* DRAWBUFFERS:012 */
        #ifdef AMETHYST_PACK_SKY
            // The pack draws the sky itself, so colortex0 starts as Iris clears it: the pack's clear color, or the
            // fog color, with no vanilla sky under it.
            gl_FragData[0] = AMETHYST_PACK_SKY;
        #else
            gl_FragData[0] = vec4(texture2D(MainColor, texcoord).rgb, 1.0);
        #endif
            gl_FragData[1] = vec4(convert(texture2D(MainDepth, texcoord).r), 0.0, 0.0, 1.0);
            gl_FragData[2] = vec4(convert(texture2D(MainDepthOpaque, texcoord).r), 0.0, 0.0, 1.0);
        }
        """;
    private static final String COPY_FRAGMENT = """
        uniform sampler2D colortex0;
        varying vec2 texcoord;
        void main() {
            vec4 shown = texture2D(colortex0, texcoord);
            gl_FragColor = vec4(shown.rgb, 1.0);
        }
        """;

    /** Draws terrain from the light: depth as OpenGL would store it, and the color of what casts the shadow. */
    private static final String SHADOW_VERTEX = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        #include <minecraft:globals.glsl>

        layout(std140) uniform AmethystShadow {
            mat4 ShadowMat;
        };

        """ + TerrainVertices.INPUT + """

        layout(location = 0) out vec2 texCoord0;
        layout(location = 1) out vec4 vertexColor;
        layout(location = 2) out float shadowDepth;

        void main() {
            vec3 pos = Position + vec3(ChunkPosition - CameraBlockPos) + CameraOffset;
            vec4 clip = ShadowMat * vec4(pos, 1.0);
            shadowDepth = clip.z / clip.w * 0.5 + 0.5;
            gl_Position = vec4(clip.xy, shadowDepth * clip.w, clip.w);
            texCoord0 = UV0;
            vertexColor = Color;
        }
        """;
    private static final String SHADOW_FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        uniform sampler2D Sampler0;

        layout(location = 0) in vec2 texCoord0;
        layout(location = 1) in vec4 vertexColor;
        layout(location = 2) in float shadowDepth;

        layout(location = 0) out vec4 depthOut;
        layout(location = 1) out vec4 colorOut;

        void main() {
            vec4 color = textureLod(Sampler0, texCoord0, 0.0);
            if (color.a < 0.5) {
                discard;
            }
            depthOut = vec4(shadowDepth, 0.0, 0.0, 1.0);
            colorOut = vec4(color.rgb * vertexColor.rgb, 1.0);
        }
        """;
    private static final Identifier SHADOW_SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer",
        "shaderpack/shadow");
    private static final Set<String> SHADOW_DEPTH = Set.of("shadowtex0", "shadowtex1",
        "shadow", "watershadow");
    private static final Set<String> SHADOW_COLOR = Set.of("shadowcolor", "shadowcolor0",
        "shadowcolor1");

    /** Halves one mip level of a color buffer into the next. */
    private static final Identifier DOWNSAMPLE_SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer",
        "core/pack_downsample");
    private static final String DOWNSAMPLE_VERTEX = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require
        layout(location = 0) out vec2 uv;
        void main() {
            vec2 corner = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
            uv = corner;
            gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
        }
        """;
    private static final String DOWNSAMPLE_FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require
        uniform sampler2D Source;
        layout(location = 0) in vec2 uv;
        layout(location = 0) out vec4 color;
        void main() {
            // Halfway between four texels of the larger level, so the linear filter averages them.
            color = textureLod(Source, uv, 0.0);
        }
        """;
    /**
     * Writes the depth packs read for Amethyst's distant terrain: into dhDepthTex0 and dhDepthTex1 for packs with
     * Distant Horizons programs, whose normal depth there is then sky, or into depthtex0 and depthtex1 otherwise. The
     * game's depth for distant terrain is in a projection of its own, which packs could not read back.
     */
    private static final Identifier DISTANT_DEPTH_SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer",
        "core/pack_distant_depth");
    private static final String DISTANT_DEPTH_VERTEX = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require
        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            mat4 TextureMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
        };
        layout(std140) uniform Projection {
            mat4 ProjMat;
        };
        layout(std140) uniform AmethystDistantDepth {
            mat4 DepthProjection;
            vec4 DepthParams;
        };
        #define amethystTextureMat TextureMat
        #define amethystModelOffset ModelOffset
        """ + HorizonPipeline.PACK_POSITION + """
        layout(location = 0) out vec2 depthZW;
        layout(location = 1) flat out vec2 coverage;
        layout(location = 2) flat out vec4 drawnChunks;
        layout(location = 3) out vec2 cell;
        layout(location = 4) out float away;
        void main() {
            vec3 position = amethystLodPosition();
            coverage = vec2(TextureMat[0][2], TextureMat[0][3]);
        #ifdef AMETHYST_DISTANT_CLEAR
            drawnChunks = TextureMat[2];
        #else
            drawnChunks = TextureMat[3];
        #endif
        #ifdef AMETHYST_FAR
            cell = vec2(amethystWaterDepth != 0u ? 1.0 : 0.0, 0.0);
        #else
            cell = amethystCellOf(Quad, position.xz - ModelOffset.xz);
        #endif
            away = length(position);
            gl_Position = ProjMat * (ModelViewMat * vec4(position, 1.0));
            depthZW = (DepthProjection * (ModelViewMat * vec4(position, 1.0))).zw;
        }
        """;
    private static final String DISTANT_DEPTH_FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require
        layout(std140) uniform AmethystDistantDepth {
            mat4 DepthProjection;
            vec4 DepthParams;
        };
        layout(location = 0) in vec2 depthZW;
        layout(location = 1) flat in vec2 coverage;
        layout(location = 2) flat in vec4 drawnChunks;
        layout(location = 3) in vec2 cell;
        layout(location = 4) in float away;
        """ + HorizonPipeline.FADE + HorizonPipeline.HAND_OVER + """
        layout(location = 0) out vec4 packDepth;
        layout(location = 1) out vec4 packDepthOpaque;
        layout(location = 2) out vec4 dhDepth;
        layout(location = 3) out vec4 dhDepthOpaque;
        void main() {
        #ifdef AMETHYST_FAR
            amethystFarFade(coverage.x, coverage.y, away);
            if (cell.x < 0.5) discard;
        #else
            amethystFade(coverage.x, coverage.y, away);
            amethystHandOver(drawnChunks, cell);
        #endif
            // Never 1, which is sky.
            float depth = clamp(depthZW.x / depthZW.y * 0.5 + 0.5, 0.0, 0.99999994);
            bool dh = DepthParams.x > 0.5;
            packDepth = vec4(dh ? 1.0 : depth, 0.0, 0.0, 1.0);
            packDepthOpaque = packDepth;
            dhDepth = vec4(dh ? depth : 1.0, 0.0, 0.0, 1.0);
            dhDepthOpaque = dhDepth;
        }
        """;
    /**
     * The same for all solid distant terrain at once, from the depth it was drawn with: distant depths are far below any
     * the game uses, so each pixel says itself whether it is distant and how far. Drawing the terrain again for this
     * took as long as drawing it.
     */
    private static final Identifier OPAQUE_DISTANT_DEPTH_SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer",
        "core/pack_distant_depth_opaque");
    private static final String OPAQUE_DISTANT_DEPTH_FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require
        layout(std140) uniform AmethystDistantDepth {
            mat4 DepthProjection;
            vec4 DepthParams;
            // From the clip space distant terrain is drawn in, with a depth row of (0, 0, 0, 1), to the pack's.
            mat4 DepthFromClip;
        };
        uniform sampler2D MainDepth;
        layout(location = 0) in vec2 uv;
        layout(location = 0) out vec4 packDepth;
        layout(location = 1) out vec4 packDepthOpaque;
        layout(location = 2) out vec4 dhDepth;
        layout(location = 3) out vec4 dhDepthOpaque;
        void main() {
            float raw = texelFetch(MainDepth, ivec2(uv * vec2(textureSize(MainDepth, 0))), 0).r;
            if (raw <= 0.0 || raw > %1$s * 1000.0) discard;
            float w = %1$s / raw;
            vec4 clip = DepthFromClip * vec4((uv * 2.0 - 1.0) * w, 1.0, w);
            // Never 1, which is sky.
            float depth = clamp(clip.z / clip.w * 0.5 + 0.5, 0.0, 0.99999994);
            bool dh = DepthParams.x > 0.5;
            packDepth = vec4(dh ? 1.0 : depth, 0.0, 0.0, 1.0);
            packDepthOpaque = packDepth;
            dhDepth = vec4(dh ? depth : 1.0, 0.0, 0.0, 1.0);
            dhDepthOpaque = dhDepth;
        }
        """.formatted(HorizonView.DEPTH_SCALE);
    private static final Pattern MIPMAPPED = Pattern.compile(
        "const\\s+bool\\s+(colortex\\d+|gcolor|gdepth|gnormal|composite|gaux[1-4])MipmapEnabled\\s*=\\s*true");

    static {
        SOURCES.put(SHADOW_SHADER, new String[] {SHADOW_VERTEX, SHADOW_FRAGMENT});
        SOURCES.put(PackFade.SHADER, new String[] {DOWNSAMPLE_VERTEX, PackFade.FRAGMENT});
        SOURCES.put(DOWNSAMPLE_SHADER, new String[] {DOWNSAMPLE_VERTEX, DOWNSAMPLE_FRAGMENT});
        SOURCES.put(DISTANT_DEPTH_SHADER, new String[] {DISTANT_DEPTH_VERTEX, DISTANT_DEPTH_FRAGMENT});
        SOURCES.put(OPAQUE_DISTANT_DEPTH_SHADER, new String[] {DOWNSAMPLE_VERTEX, OPAQUE_DISTANT_DEPTH_FRAGMENT});
    }

    private static volatile String selected = readSelection();
    /** The buffers this frame's terrain was drawn with, which the pack's terrain program draws with again. */
    private static GpuBufferSlice terrainTransform;
    private static GpuBufferSlice terrainProjection;
    private static volatile String status = "Off";
    private static Renderer renderer, loading;
    private static String rejected;
    /**
     * Packs switched away from, still compiled, most recent first. Switching back to one is immediate. Each frees its
     * display-sized buffers while it waits; its programs, textures, shadow maps and storage images stay.
     */
    private static final ArrayDeque<Renderer> WARM = new ArrayDeque<>();
    private static final int MAX_WARM = Integer.getInteger("amethyst.packCache", 3);
    /** How much GPU memory waiting packs may hold together, in MiB. */
    private static final long WARM_BUDGET = Long.getLong("amethyst.packCacheMiB", 1536L) << 20;
    private static int sequence;

    public static String activeName() {
        return renderer == null ? null : renderer.name;
    }
    private static int generation;

    private ShaderPacks() {}

    /** Returns the pack chosen in the settings, or null for none. */
    public static String selected() {
        return selected;
    }

    public static String status() {
        return status;
    }

    /** One line for the debug screen: the active pack, its state and its shadow map, or null when none is chosen. */
    public static String debugLine() {
        String name = selected;
        if (name == null) {
            return null;
        }
        String shown = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        shown = shown.endsWith(".zip") ? shown.substring(0, shown.length() - 4) : shown;
        var active = renderer;
        if (active == null || active.failed != null || !status.startsWith("Running")) {
            return "Shader pack: " + shown + " (" + status + ")";
        }
        return String.format(Locale.ROOT, "Shader pack: %s, %d programs, shadow %d px over %.0f blocks", shown,
            active.passes.size() + (active.finalPass == null ? 0 : 1), active.uniforms.shadowResolution,
            active.uniforms.shadowDistance);
    }

    /** Only the include-free, translated source provider owned by a pack build. */
    public static boolean isTranslatedPackSource(Object source) { return PackBuild.isPackSource(source); }

    public static List<String> available() {
        return ShaderPack.available(Minecraft.getInstance().gameDirectory.toPath());
    }

    public static void select(String name) {
        rejected = null;
        selected = name;
        try {
            Files.writeString(CONFIG, name == null ? "" : name, StandardCharsets.UTF_8);
        } catch (IOException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Could not save the shader pack choice", exception);
        }
    }

    /** Asks for the pack to be read and compiled again, for example after editing it. */
    public static void reload() {
        rejected = null;
        generation++;
    }

    static void optionsChanged(String name) {
        if (name.equals(rejected)) rejected = null;
        // Only this pack is built again: other waiting packs stay usable.
        WARM.forEach(warm -> { if (warm.name.equals(name)) warm.stale = true; });
        if (loading != null && loading.name.equals(name)) loading.stale = true;
        if (renderer != null && renderer.name.equals(name)) renderer.stale = true;
    }

    private static String readSelection() {
        String forced = System.getProperty("amethyst.shaderPack");
        if (forced != null) {
            return forced.isBlank() ? null : forced;
        }
        try {
            if (Files.isRegularFile(CONFIG)) {
                String name = Files.readString(CONFIG, StandardCharsets.UTF_8).trim();
                return name.isEmpty() ? null : name;
            }
        } catch (IOException ignored) {
            // No choice saved.
        }
        return null;
    }

    /** Called as the world's terrain is drawn, with the transform and projection buffers it uses. */
    public static void captureTerrainTransforms(GpuBufferSlice transform, GpuBufferSlice projection) {
        terrainTransform = transform;
        terrainProjection = projection;
    }

    /** Supplies the source of a shader pack program to the game's compiler, or null for other shaders. */
    public static String shader(Identifier id, ShaderType type) {
        var sources = SOURCES.get(id);
        if (sources == null) {
            return null;
        }
        return type == ShaderType.VERTEX ? sources[0] : type == ShaderType.FRAGMENT ? sources[1] : null;
    }

    /** Called when the world has been drawn into the main image. */
    public static void apply(CameraRenderState camera, Matrix4fc levelProjection,
            PlayerRenderState player,
            EntityRenderDispatcher dispatcher) {
        if (renderer == null || camera.isPanoramicMode || !TerrainBatches.isVulkan()) return;
        String name = renderer.name;
        EntityDraws.stop();
        if (renderer.failed == null) {
            try {
                renderer.render(camera, levelProjection, player, dispatcher);
                renderer.failedFrames = 0;
            } catch (RuntimeException exception) {
                // One bad frame (a buffer freed mid-frame, say) shows the game's own picture for that frame; only a
                // pack that keeps failing is turned off.
                renderer.pending = false;
                if (renderer.failedFrames++ == 0) {
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} skipped a frame", name, exception);
                }
                if (renderer.failedFrames >= 60) {
                    renderer.failed = failureMessage(exception);
                    status = "Failed: " + renderer.failed;
                    LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} failed", name, exception);
                }
            }
        }
    }

    /** The macros every program of a pack starts with, on this computer. */
    static LinkedHashMap<String, String> standardDefines() {
        var defines = new LinkedHashMap<>(PackTranslator.STANDARD_DEFINES);
        var device = RenderSystem.tryGetDevice();
        if (device != null) {
            var info = device.getDeviceInfo();
            defines.putAll(PackTranslator.graphicsCard(info.vendorName(), info.name()));
        }
        return defines;
    }

    /** Whether the active pack still draws more of this frame (water, deferred and composite programs) later. */
    public static boolean finishesLater() {
        return renderer != null && renderer.failed == null && renderer.pending;
    }

    /** Called when the world has been drawn and the game is about to draw the hand. */
    public static void beforeHand() {
        if (renderer != null && renderer.failed == null && renderer.pending) {
            if (renderer.hand != null) {
                renderer.saveWorldDepth();
                EntityDraws.begin(EntityDraws.HAND);
            } else {
                // Without a hand program the game's own hand is drawn over the pack's picture.
                afterHand(false);
            }
        }
    }

    /** Called once the game drew the hand, or at the end of the frame if it did not: the rest of the pack runs. */
    public static void afterHand(boolean handDrawn) {
        EntityDraws.stop();
        if (renderer != null && renderer.failed == null && renderer.pending) {
            try {
                renderer.finish(handDrawn);
            } catch (RuntimeException exception) {
                renderer.failed = failureMessage(exception);
                status = "Failed: " + renderer.failed;
                LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} failed", renderer.name, exception);
            }
        }
        // If the pack did not finish this frame, the held-back draws go where the game would have put them.
        var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        drawOverlays(encoder, main.getColorTextureView(), main.getDepthTextureView(), EntityDraws.OVERLAYS);
        drawOverlays(encoder, main.getColorTextureView(), main.getDepthTextureView(), EntityDraws.HAND_OVERLAYS);
        EntityDraws.holdOverlays(false);
    }

    /** Called when the world, hand and pack are drawn, before the HUD. */
    public static void fade() {
        PackFade.frame();
    }

    /** Draws the game's held-back draws, such as name tags and block outlines, over the image. */
    private static void drawOverlays(CommandEncoder encoder, GpuTextureView color,
            GpuTextureView depth, List<EntityDraws.Overlay> overlays) {
        if (overlays.isEmpty()) {
            return;
        }
        var descriptor = RenderPassDescriptor.builder(() -> "Amethyst game overlays")
            .withColorAttachment(color, Optional.empty())
            .withDepthAttachment(depth, OptionalDouble.empty());
        try (var pass = encoder.createRenderPass(descriptor.build())) {
            EntityDraws.drawOverlays(pass, overlays);
        }
    }

    private static String failureMessage(Throwable error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private static void activate(Renderer next) {
        var old = renderer;
        renderer = next;
        if (old != null && old != next) {
            if (old.compatible() && old.failed == null && old.warmBytes() <= WARM_BUDGET && MAX_WARM > 0) {
                old.sleep();
                WARM.addFirst(old);
                trimWarm();
            } else old.close();
        }
        if (next == null || next.failed != null) {
            EntityDraws.configure(Set.of(), Map.of(), Map.of());
            status = next == null ? "Off" : "Failed: " + next.failed;
            return;
        }
        next.uniforms.resetHistory();
        PackFade.begin();
        EntityDraws.configure(next.kinds, next.entityIds, next.uniforms.blockIds);
        status = next.runningStatus();
    }

    /** Closes the oldest waiting packs until the rest fit the count and memory budget. */
    private static void trimWarm() {
        long total = 0;
        int kept = 0;
        for (var iterator = WARM.iterator(); iterator.hasNext(); ) {
            var warm = iterator.next();
            long bytes = warm.warmBytes();
            if (kept < MAX_WARM && total + bytes <= WARM_BUDGET) {
                total += bytes;
                kept++;
            } else {
                iterator.remove();
                warm.close();
            }
        }
    }

    private static void switchPack() {
        String name = selected;
        WARM.removeIf(warm -> {
            if (warm.compatible()) return false;
            warm.close();
            return true;
        });
        if (renderer != null && !renderer.compatible()) activate(null);
        if (name == null && renderer != null) activate(null);
        boolean switching = name != null && !name.equals(rejected) && (renderer == null || !renderer.name.equals(name));
        if (!switching || !levelFrame) {
            PackFade.idle();
        } else if (!PackFade.prepare() && !WARM.isEmpty()) {
            // A waiting pack would take over at once: one more frame, to keep the picture it replaces.
            return;
        }
        if (name != null && (renderer == null || !renderer.name.equals(name))) {
            for (var warm : WARM) {
                if (warm.name.equals(name)) {
                    WARM.remove(warm);
                    activate(warm);
                    LoggerFactory.getLogger("Amethyst Renderer").info("Reused shader pack {}", name);
                    break;
                }
            }
        }
        if (loading != null && !loading.stale && (!loading.name.equals(name) || !loading.compatible())) {
            LoggerFactory.getLogger("Amethyst Renderer").info("Stopped loading shader pack {} for {} ({}): now {} for {}"
                + " ({})", loading.name, loading.dimensionId, loading.distant ? "distant terrain" : "no distant terrain",
                name, currentDimension(), GraphicsProfiles.expectsDistantTerrain(Minecraft.getInstance())
                    ? "distant terrain" : "no distant terrain");
        }
        if (loading != null && (!loading.name.equals(name) || !loading.compatible())) {
            loading.stale = true;
            loading.job.cancel();
        }
        if (loading != null && loading.job.advance()) {
            var ready = loading;
            loading = null;
            if (ready.compatible() && ready.name.equals(name)) {
                if (!ready.job.completed() || ready.failed != null) {
                    // Keep the last working pack. A new selection, reload or option change retries this pack.
                    rejected = name;
                    status = "Failed: " + (ready.failed == null ? "Shader compilation interrupted" : ready.failed);
                    ready.close();
                    return;
                }
                activate(ready);
                ready.job.report(name);
                LoggerFactory.getLogger("Amethyst Renderer").info("Prepared shader pack {} in {} ms", name,
                    (System.nanoTime() - ready.started) / 1_000_000L);
            } else ready.close();
        }
        if (name == null) {
            status = "Off";
        } else if (name.equals(rejected)) {
            return;
        } else if (renderer == null || !renderer.name.equals(name)) {
            if (loading == null) {
                loading = new Renderer(name, generation);
                loading.job.start(loading::preparePack);
            }
            status = loading.loadingStatus;
        } else if (status.startsWith("Loading ") || status.startsWith("Failed:")) {
            status = renderer.failed != null ? "Failed: " + renderer.failed : renderer.runningStatus();
        }
    }

    /**
     * Called when the game resets its world rendering: on joining or leaving a world, changing dimension or render
     * distance, and reloading resources. Packs used to be closed here, so the one loaded in the menu was thrown away
     * as the world opened, and every such change rebuilt it. They now stay; switching drops those that no longer fit
     * (another dimension, distant terrain switched, new block atlas). Only time-based history starts over.
     */
    public static void levelReset() {
        PackFade.cancel();
        if (renderer != null) renderer.uniforms.resetHistory();
        rejected = null;
    }

    /** Set while the game draws a world, so the menus' frames know not to drive the pack switch as well. */
    private static boolean levelFrame;

    /**
     * The dimension a pack is built for: the world's, or before a world is open the Overworld, where most worlds
     * start, so the chosen pack is ready by the time the world appears.
     */
    private static Identifier currentDimension() {
        var level = Minecraft.getInstance().level;
        return level != null ? level.dimension().identifier() : Level.OVERWORLD.identifier();
    }

    /** Called when the frame limiter would wait: lets a loading pack use that time. */
    public static void packFrameIdle(long deadline) {
        if (loading != null && !loading.stale) loading.job.idle(deadline);
    }

    /**
     * Called at the start of every frame the game draws. In menus and on loading screens no world is drawn, so the
     * chosen pack is loaded from here: it used to start only once the world showed, which then ran without it.
     */
    public static void frame() {
        if (levelFrame) {
            levelFrame = false;
        } else if (TerrainBatches.isVulkan() && Minecraft.getInstance().isGameLoadFinished()) {
            // Not while the game loads its resources: packs read the block atlas and registries.
            switchPack();
        }
    }

    /** Switch before recording any draws. A partial build must never receive a frame. */
    public static void beforeLevel() {
        levelFrame = true;
        if (TerrainBatches.isVulkan()) switchPack();
        var cameraPosition = Minecraft.getInstance().gameRenderer.mainCamera().position();
        EntityCullingCompat.update(cameraPosition.x, cameraPosition.z);
        EntityDraws.holdOverlays(renderer != null && renderer.failed == null);
        if (renderer != null && renderer.failed == null && (renderer.entities != null
                || renderer.entitiesTranslucent != null || renderer.weather != null || !renderer.drawPasses.isEmpty())) {
            EntityDraws.lateParticles = PackUniforms.underWater
                && "after".equalsIgnoreCase(renderer.switches.getOrDefault("particles.ordering", "").trim());
            EntityDraws.begin(EntityDraws.LEVEL);
        } else {
            EntityDraws.LEVEL.clear();
        }
    }

    /**
     * How far from the camera entities cast shadows with the active shader pack, in blocks: the shadow map's reach,
     * or 0 when no entity shadows are drawn.
     */
    public static double entityShadowReach() {
        var active = renderer;
        return active != null && active.failed == null && active.entityShadows
            ? active.uniforms.shadowDistance : 0.0;
    }

    /** Whether the active shader pack turns off the game's sun, moon or stars, as {@code sun=false} does. */
    public static boolean switchedOff(String name) {
        return renderer != null && renderer.failed == null
            && "false".equalsIgnoreCase(renderer.switches.getOrDefault(name, "true").trim());
    }

    /** The active shader pack's sunPathRotation in degrees, which turns the sun, moon and stars; 0 without one. */
    public static float sunPathRotation() {
        var active = renderer;
        return active != null && active.failed == null ? active.uniforms.sunPathRotation : 0.0F;
    }

    /** Whether the active shader pack draws rain and snow with its own program this frame. */
    public static boolean drawsWeather() {
        return renderer != null && renderer.failed == null && renderer.weather != null;
    }

    /** Whether the active shader pack draws see-through entities with its own program this frame. */
    public static boolean drawsTranslucentEntities() {
        return renderer != null && renderer.failed == null && renderer.entitiesTranslucent != null;
    }

    /** The hand is collected only after its world depth is saved. A pack without a compiled
     * see-through hand program still needs vanilla's depth for the ordinary hand fallback. */
    static boolean drawsTranslucentHand() {
        var active = renderer;
        return active != null && active.pending && active.worldDepthSaved && active.handTranslucent != null;
    }

    /** Whether the game's clouds are hidden for the active shader pack, which draws its own. */
    public static boolean hidesClouds() {
        return renderer != null && renderer.failed == null && renderer.hideClouds;
    }

    /** Shadow map reach in sections, or zero when no separate caster list is needed. */
    public static int shadowRadius() {
        var active = renderer;
        if (active == null || active.failed != null || active.shadowPipeline == null) return 0;
        return (int) Math.ceil(active.uniforms.shadowDistance / 16.0);
    }

    /**
     * Whether the pack draws the opaque terrain itself, so the game skips its own. The pack's terrain then writes
     * its own depth, as in Iris: drawn only where the game's terrain was, every texel a pack moves back (waving
     * leaves and plants) would leave a hole down to the sky.
     */
    public static boolean drawsTerrain() {
        var current = renderer;
        return current != null && current.failed == null && current.terrain != null;
    }

    /** Whether the pack also draws solid distant terrain, with its depth, so the game's own draw of it is left out. */
    static boolean drawsDistant() {
        return drawsTerrain() && renderer.ownDistant;
    }

    /** Whether the pack also draws the land past the blocks: its ground, and water over that if it draws any. */
    static boolean drawsFar() {
        return drawsDistant() && renderer.lodFar != null && (renderer.lodWater == null || renderer.lodWaterFar != null);
    }

    /** Whether the active shader pack draws translucent terrain with its own water program. */
    public static boolean drawsWater() {
        return renderer != null && renderer.failed == null && renderer.water != null;
    }

    public static void close() {
        PackFade.cancel();
        if (loading != null) loading.close();
        if (renderer != null) renderer.close();
        WARM.forEach(Renderer::close);
        WARM.clear();
        loading = renderer = null;
        rejected = null;
        EntityDraws.configure(Set.of(), Map.of(), Map.of());
        status = "Off";
    }

    /** A compiled compute program and what the renderer binds for it. */
    private record ComputePass(PackStorage.Compute compute, Pass pass) {}

    private static final Pattern COLOR_IMAGE = Pattern.compile("\\bcolorimg(\\d+)\\b");

    /**
     * A compiled program. {@code all} holds several pipelines for a program whose buffers blend differently: the game's
     * renderer takes one blend per pipeline, so each blend gets its own, writing only its buffers, and the program is
     * drawn once with each.
     */
    private record Pass(String name, RenderPipeline pipeline, CompiledRenderPipeline compiled, int[] targets,
            List<String> samplers, Map<String, String> types, List<CompiledRenderPipeline> all, DepthFirst depthFirst) {
        Pass {
            if (compiled == null) all = List.of();
            else if (all.isEmpty()) all = List.of(compiled);
            else {
                var ordered = new ArrayList<CompiledRenderPipeline>(1 + all.size());
                ordered.add(compiled);
                ordered.addAll(all);
                all = List.copyOf(ordered);
            }
        }
        Pass(String name, RenderPipeline pipeline, CompiledRenderPipeline compiled, int[] targets, List<String> samplers,
                Map<String, String> types) {
            this(name, pipeline, compiled, targets, samplers, types, List.of(), null);
        }



    }

    /** A program that draws only the depth of the same pixels, and the full one for after it, which writes none. */
    private record DepthFirst(CompiledRenderPipeline depth, CompiledRenderPipeline color) {}

    /** The {@code texture.<stage>} group a pack program reads its textures from, or null for Amethyst's own. */
    private static String textureGroup(String program) {
        if (program.startsWith("amethyst_")) {
            return null;
        }
        if (program.startsWith("shadowcomp")) {
            return "shadowcomp";
        }
        if (program.startsWith("shadow")) {
            return "shadow";
        }
        if (program.startsWith("deferred")) {
            return "deferred";
        }
        if (program.startsWith("composite") || program.equals("final")) {
            return "composite";
        }
        if (program.startsWith("prepare")) {
            return "prepare";
        }
        if (program.startsWith("begin")) {
            return "begin";
        }
        return "gbuffers";
    }

    private static final class Renderer implements AutoCloseable {
        final String name;
        final int generation;
        /** The dimension the pack was loaded for, such as minecraft:the_nether. */
        final String dimension;
        /** Whether distant terrain was on when the pack was built: packs then see DISTANT_HORIZONS. */
        final boolean distant = GraphicsProfiles.expectsDistantTerrain(Minecraft.getInstance());
        /** Whether the distant terrain programs are the pack's own dh_terrain and dh_water. */
        boolean dhPrograms;
        /** Frames in a row that threw while rendering. */
        int failedFrames;
        GpuTexture dhDepth0;
        GpuTextureView dhDepth0View;
        GpuTexture dhDepth1;
        GpuTextureView dhDepth1View;
        /** See WATER_FLOOR_FRAGMENT. Null when the pack's water needs none. */
        GpuTexture floorDepth;
        GpuTextureView floorDepthView;
        Pass waterFloor;
        GpuBuffer distantDepthParams;
        final ByteBuffer distantDepthData = ByteBuffer.allocateDirect(144).order(ByteOrder.nativeOrder());
        /** Whether {@link #lod} writes the depth of distant terrain itself. */
        boolean ownDistant;
        /** Whether {@link #lod} and {@link #terrain} are quicker with their depth first. It pays off for packs that light them right away. */
        private final QuickerWay distantWay;
        private final QuickerWay nearWay;
        CompiledRenderPipeline distantDepthOpaque;
        CompiledRenderPipeline distantDepthClear;
        CompiledRenderPipeline distantDepthFar;
        final List<Pass> passes = new ArrayList<>();
        Pass prepare;
        /** The pack's images, storage buffers and compute programs, or null when it has none of them. */
        PackStorage storage;
        /** Compute programs by the pass they run before, each with the samplers it reads. */
        final Map<String, List<ComputePass>> computes = new HashMap<>();
        List<String> setupPasses = List.of();
        List<String> beginPasses = List.of();
        List<String> shadowcompPasses = List.of();
        /** The pack's own prepare programs, after the shadow map. */
        final List<Pass> packPrepare = new ArrayList<>();
        boolean setupDone;
        /** Color buffers programs write as images: colorimgN. */
        final boolean[] storageColors = new boolean[PackTranslator.COLOR_BUFFERS];
        /** Color buffers made usable as images: those of storageColors the GPU can write in their format. */
        final boolean[] storageMade = new boolean[PackTranslator.COLOR_BUFFERS];
        boolean storageShadowColors;
        /** Whether the GPU runs geometry programs. */
        boolean geometryStage;
        boolean independentBlend;
        Map<String, long[]> indirect = Map.of();
        Pass copy;
        Pass finalPass;
        Pass terrain;
        Pass entities;
        Pass entitiesTranslucent;
        /** Whether see-through entities are drawn with the translucents, after the deferred programs. */
        boolean entitiesAfterDeferred;
        Pass hand;
        /** The hand's see-through items: gbuffers_hand_water, or the hand program blended. */
        Pass handTranslucent;
        /** Writes the hand into the saved world depth. */
        Pass handOcclude;
        /** The world's depth, kept from just before the game clears it for the hand. */
        GpuTexture worldDepth;
        GpuTextureView worldDepthView;
        boolean worldDepthSaved;
        Pass weather;
        /** Programs for the other draws the pack takes over: particles, sun and moon, beacons, glint, eyes, blocks. */
        final Map<EntityDraws.Kind, Pass> drawPasses = new EnumMap<>(EntityDraws.Kind.class);
        /** Switches from shaders.properties, such as sun=false. */
        Map<String, String> switches = Map.of();
        /** Each recorded draw's entityId, blockEntityId, item and render stage, 256 bytes apart. */
        GpuBuffer levelIds;
        GpuBuffer bodyIds;
        final PlayerShadow playerShadow = new PlayerShadow();
        GpuBuffer handIds;
        final Set<EntityDraws.Kind> closedLogged = EnumSet.noneOf(EntityDraws.Kind.class);
        /** Whether the game's clouds stay hidden: the pack says clouds=off, or its cloud program draws nothing. */
        boolean hideClouds;
        /** Writes the hand's depth into depthtex0 where the hand was drawn, the way Iris scales it. */
        Pass handDepth;
        /** The texture entity and hand draws read instead of the block atlas, while they are drawn. */
        GpuTextureView albedo;
        GpuSampler albedoSampler;
        /** Set once the world part of a frame ran; the rest runs after the hand. */
        boolean pending;
        int pendingPass;
        Pass water;
        GpuTexture blockIds;
        GpuTextureView blockIdsView;
        GpuTexture depth1;
        GpuTextureView depth1View;
        /** Turns the game's depth into the pack's depthtex0 again once water has been drawn. */
        Pass redepth;
        /** Copies the depth of the pack's opaque world into depthtex0 and depthtex1 (see drawsTerrain). */
        Pass worldDepthCopy;
        boolean needsFocus;
        float focusHalfLife = 1.0F;
        Pass focusPass;
        /** Moves the pack's smooth() values once a frame, and where they are kept. */
        Pass smoothPass;
        int smoothCount;
        final GpuTexture[] smoothTextures = new GpuTexture[2];
        final GpuTextureView[] smoothViews = new GpuTextureView[2];
        int smoothIndex;
        boolean smoothValid;
        final GpuTexture[] focusTextures = new GpuTexture[2];
        final GpuTextureView[] focusViews = new GpuTextureView[2];
        int focusIndex;
        boolean focusValid;
        private static final String FOCUS_FRAGMENT = """
            uniform sampler2D MainDepth;
            uniform sampler2D amethystPreviousFocus;
            uniform float frameTime;
            void main() {
                float current = 1.0 - texture2DLod(MainDepth, vec2(0.5), 0.0).r;
                float history = texelFetch(amethystPreviousFocus, ivec2(0), 0).r;
                float weight = 1.0 - exp2(-max(frameTime, 0.0) * AMETHYST_FOCUS_RATE);
                gl_FragData[0] = vec4(mix(history, current, weight), 0.0, 0.0, 1.0);
            }
            """;
        Pass sky;
        /** The pack's terrain and water programs for Amethyst's distant terrain. */
        Pass lod;
        Pass lodWater;
        /** The same two for the land past the blocks, see {@link FarWorld}, or null. */
        Pass lodFar;
        Pass lodWaterFar;
        /**
         * The pack's water program for distant water inside the render distance, when its dh_water draws the rest:
         * Photon's dh_water is made for water far away and showed as a dark band where it stood in for chunks not
         * loaded yet. Null when lodWater draws all distant water.
         */
        Pass lodWaterInside;
        private boolean distantWaterLogged;
        Pass packShadow;
        /** The pack's shadow program for entities and block entities. */
        Pass packShadowEntities;
        /** Whether all entities cast shadows; without it packShadowEntities draws the player alone. */
        boolean entityShadows;
        /** The pack's shadow programs for cut-out terrain, translucent terrain and block entities, or null. */
        Pass packShadowCutout;
        Pass packShadowWater;
        Pass packShadowBlock;
        boolean distantLogged;
        String failed;
        int width;
        int height;
        final GpuTexture[][] colors = new GpuTexture[PackTranslator.COLOR_BUFFERS][2];
        final GpuTextureView[][] views = new GpuTextureView[PackTranslator.COLOR_BUFFERS][2];
        /** Buffers some program reads with mip levels, and per program the buffers it asks to have them. */
        final boolean[] mipmapped = new boolean[PackTranslator.COLOR_BUFFERS];
        final Map<String, BitSet> mipmapsFor = new HashMap<>();
        /** For mipmapped buffers: a view of every level, and one view per level to draw into. */
        final GpuTextureView[][] mipViews = new GpuTextureView[PackTranslator.COLOR_BUFFERS][2];
        final GpuTextureView[][][] levelViews = new GpuTextureView[PackTranslator.COLOR_BUFFERS][2][];
        final Map<GpuFormat, CompiledRenderPipeline> downsamplers = new EnumMap<>(GpuFormat.class);
        final int[] read = new int[PackTranslator.COLOR_BUFFERS];
        GpuTexture depth;
        GpuTextureView depthView;
        GpuTexture noise;
        GpuTextureView noiseView;
        GpuTexture white;
        GpuTextureView whiteView;
        GpuTexture flatNormal;
        GpuTextureView flatNormalView;
        GpuTexture black;
        GpuTextureView blackView;
        GpuBuffer frame;
        ByteBuffer frameData;
        final PackUniforms uniforms = new PackUniforms();
        final boolean[] used = new boolean[PackTranslator.COLOR_BUFFERS];
        boolean wantsShadow;
        CompiledRenderPipeline shadowPipeline;
        GpuTexture shadowDepth;
        GpuTextureView shadowDepthView;
        GpuTexture shadowColor;
        GpuTextureView shadowColorView;
        GpuTexture shadowColor1;
        GpuTextureView shadowColor1View;
        GpuTexture shadowZ;
        /** The shadow depth before translucent terrain was drawn into it: shadowtex1. */
        GpuTexture shadowZOpaque;
        GpuTextureView shadowZOpaqueView;
        /** Whether this frame's shadow map has translucent terrain, so shadowtex1 differs from shadowtex0. */
        boolean shadowTranslucentDrawn;
        GpuTextureView shadowZView;
        GpuBuffer shadowMatrix;
        final ByteBuffer shadowData = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());

        /** {@code size.buffer} sizes and {@code flip} overrides from shaders.properties. */
        Map<Integer, float[]> bufferSizes = Map.of();
        Map<String, Boolean> flips = Map.of();
        // Pack textures are loaded for this renderer's lifetime. Never cache color/depth/history views here.
        final Map<Pass, Map<String, PackTextures.Bound>> staticOverrides = new IdentityHashMap<>();
        // Sizes are fixed until closeTargets/resize. Pack targets and directives are immutable after loading.
        final Map<Pass, Integer> flipMasks = new IdentityHashMap<>();
        Map<String, String> blends = Map.of();
        Map<String, String> alphaTests = Map.of();
        /** The width and height of each color buffer: the screen's, or the pack's {@code size.buffer}. */
        final int[][] sizes = new int[PackTranslator.COLOR_BUFFERS][2];

        /** The pack's own textures, and which sampler names they take in each group of programs. */
        PackTextures textures;
        final Map<String, Map<String, List<PackProperties.TextureSpec>>> stageTextures = new HashMap<>();
        final Map<String, PackProperties.TextureSpec> customTextures = new HashMap<>();
        PackProperties.TextureSpec noiseSpec;

        /**
         * The pack's texture for a sampler in a group of programs: {@code texture.<group>.<name>}, where a name may
         * carry a suffix such as {@code colortex6.1} so a 2D and a 3D texture can share it, then
         * {@code customTexture.<name>}. Shadow programs also read the gbuffers textures.
         */
        private PackTextures.Bound packTexture(String group, String sampler, String type) {
            if (textures == null) {
                return null;
            }
            boolean volume = "sampler3D".equals(type);
            for (String each : group.equals("shadow") ? new String[] {"shadow", "gbuffers"} : new String[] {group}) {
                var named = stageTextures.get(each);
                var specs = named == null ? null : named.get(sampler);
                if (specs != null) {
                    for (var spec : specs) {
                        if (spec.is3d() == volume) {
                            var bound = textures.get(spec);
                            if (bound != null) {
                                return bound;
                            }
                        }
                    }
                }
            }
            var custom = customTextures.get(sampler);
            return custom != null && custom.is3d() == volume ? textures.get(custom) : null;
        }

        /** The macros one program is translated with: its 3D texture layouts and its alpha test. */
        private String volumeDefines(String program) {
            String group = textureGroup(program);
            var out = new StringBuilder(alphaDefines(alphaTests.get(program)));
            var seen = new HashSet<String>();
            var groups = group == null ? new String[0] : group.equals("shadow") ? new String[] {"shadow", "gbuffers"}
                : new String[] {group};
            for (String each : groups) {
                var named = stageTextures.get(each);
                if (named == null) {
                    continue;
                }
                named.forEach((sampler, specs) -> {
                    for (var spec : specs) {
                        if (spec.is3d() && seen.add(sampler)) {
                            var bound = textures.get(spec);
                            if (bound != null && bound.is3d()) {
                                out.append("#define ").append(PackTranslator.volumeLayout(sampler)).append(' ')
                                    .append(bound.layout()).append('\n');
                            } else {
                                seen.remove(sampler);
                            }
                        }
                    }
                });
            }
            customTextures.forEach((sampler, spec) -> {
                if (spec.is3d() && seen.add(sampler)) {
                    var bound = textures.get(spec);
                    if (bound != null && bound.is3d()) {
                        out.append("#define ").append(PackTranslator.volumeLayout(sampler)).append(' ')
                            .append(bound.layout()).append('\n');
                    }
                }
            });
            return out.toString();
        }

        /** {@code alphaTest.<program>}: "off", or a comparison such as GREATER 0.1, as macros. */
        static String alphaDefines(String value) {
            if (value == null) {
                return "";
            }
            var words = value.trim().split("\\s+");
            if (words[0].equalsIgnoreCase("off") || words[0].equalsIgnoreCase("false")) {
                return "#define AMETHYST_ALPHA_FAILS(a) false\n";
            }
            String reference = "0.1";
            if (words.length >= 2) {
                try {
                    reference = Float.toString(Float.parseFloat(words[1]));
                } catch (NumberFormatException ignored) {
                    // The usual reference.
                }
            }
            String passes = switch (words[0].toUpperCase(Locale.ROOT)) {
                case "NEVER" -> "false";
                case "ALWAYS" -> "true";
                case "LESS" -> "(a) < " + reference;
                case "LEQUAL" -> "(a) <= " + reference;
                case "EQUAL" -> "(a) == " + reference;
                case "NOTEQUAL" -> "(a) != " + reference;
                case "GEQUAL" -> "(a) >= " + reference;
                default -> "(a) > " + reference;
            };
            return "#define AMETHYST_ALPHA_REF " + reference + "\n#define AMETHYST_ALPHA_FAILS(a) (!(" + passes + "))\n";
        }

        private void readTextures(ShaderPack pack) {
            textures = new PackTextures(name, pack.textureFiles);
            pack.directives.stageTextures.forEach((group, named) -> named.forEach((sampler, spec) -> {
                // colortex6.1 is another texture for colortex6; gaux1 is colortex4.
                String base = sampler.matches(".*\\.\\d+$") ? sampler.substring(0, sampler.lastIndexOf('.')) : sampler;
                base = PackTranslator.ALIASES.getOrDefault(base, base);
                stageTextures.computeIfAbsent(group, k -> new HashMap<>())
                    .computeIfAbsent(base, k -> new ArrayList<>()).add(spec);
            }));
            customTextures.putAll(pack.directives.customTextures);
            noiseSpec = pack.directives.noise;
            // Uploads cannot happen while a frame's render pass is open, so everything loads now.
            stageTextures.values().forEach(named -> named.values().forEach(specs -> specs.forEach(textures::get)));
            customTextures.values().forEach(textures::get);
            textures.get(noiseSpec);
        }

        private Renderer(String name, int generation) {
            this.name = name;
            distantWay = new QuickerWay("Distant terrain with " + name);
            nearWay = new QuickerWay("Terrain with " + name);
            this.loadingStatus = "Loading " + name;
            this.generation = generation;
            this.dimension = dimensionId.toString();
        }

        final PackBuild job = new PackBuild();
        final long started = System.nanoTime();
        final String loadingStatus;
        final String prefix = "shaderpack/" + (++sequence) + "/";
        final Identifier dimensionId = currentDimension();
        final Path directory = Minecraft.getInstance().gameDirectory.toPath();
        final GpuFormat mainFormat = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture().getFormat();
        final Set<EntityDraws.Kind> kinds = EnumSet.noneOf(EntityDraws.Kind.class);
        Map<String, Integer> entityIds = Map.of();
        volatile boolean stale;
        private boolean closed;

        /** The block atlas the pack's block numbers were drawn from; a resource reload makes a new one. */
        final Object atlas = GameTextures.blocks();

        boolean compatible() {
            return !stale && generation == ShaderPacks.generation && atlas == GameTextures.blocks()
                && dimensionId.equals(currentDimension())
                && distant == GraphicsProfiles.expectsDistantTerrain(Minecraft.getInstance());
        }

        /** Roughly how much GPU memory this pack holds while it waits, in bytes. */
        long warmBytes() {
            long bytes = storage == null ? 0 : storage.bytes();
            if (shadowDepth != null) {
                long side = uniforms.shadowResolution;
                bytes += side * side * 20; // Two depth, two color and one float shadow map, four bytes each.
            }
            return bytes;
        }

        /** Frees what is sized to the display and stops drawing, keeping the programs for a later switch back. */
        void sleep() {
            closeTargets();
            closeWorldDepth();
            width = height = 0;
            pending = false;
            failedFrames = 0;
            setupDone = false; // Setup programs run again when the pack comes back, as on a fresh load.
            if (storage != null) storage.sleep();
        }

        String runningStatus() {
            return passes.isEmpty() && finalPass == null ? "No programs in " + name
                : "Running, " + (passes.size() + (finalPass == null ? 0 : 1)) + " programs";
        }

        void preparePack() {
            try {
                build();
            } catch (IOException | RuntimeException | LinkageError | StackOverflowError exception) {
                failed = failureMessage(exception);
                if (!stale && !(exception instanceof CancellationException)) {
                    LoggerFactory.getLogger("Amethyst Renderer").error("Could not load shader pack {}", name, exception);
                }
            } finally {
                PackTranslator.STORAGE.remove();
            }
        }



        private void build() throws IOException {
            job.checkOpen();
            var loadDefines = standardDefines();
            if (distant) {
                loadDefines.put("DISTANT_HORIZONS", "");
            }
            long sourceStart = System.nanoTime();
            var pack = ShaderPack.load(directory, name, dimension, loadDefines);
            job.sourceTime(System.nanoTime() - sourceStart);
            if (!pack.unsupported.isEmpty()) {
                LoggerFactory.getLogger("Amethyst Renderer").warn(
                    "Shader pack {} has world programs that Amethyst does not run yet: {}", name, pack.unsupported);
            }
            job.upload(() -> {
                var vk = PackStorage.vulkan();
                geometryStage = vk != null && PackStorage.hasFeature(vk, "geometryShader");
                independentBlend = vk != null && PackStorage.hasFeature(vk, "independentBlend");
            });
            if (!pack.geometryPrograms.isEmpty() && !geometryStage) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} programs skipped: their geometry programs"
                    + " add or move vertices, and this GPU has no geometry stage: {}", name, pack.geometryPrograms);
            }
            if (!pack.missingIncludes.isEmpty()) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} includes files it does not have: {}",
                    name, pack.missingIncludes);
            }
            PackTranslator.STORAGE.set(PackTranslator.Storage.of(pack.directives.images.values()));
            job.upload(() -> buildStorage(pack));
            job.upload(() -> readTextures(pack));
            bufferSizes = pack.directives.bufferSizes;
            flips = pack.directives.flips;
            blends = pack.directives.blends;
            alphaTests = pack.directives.alphaTests;
            switches = pack.directives.switches;
            var failedCustoms = new ArrayList<String>();
            uniforms.usesLightning = pack.usesLightning;
            var customs = PackTranslator.customUniforms(pack.properties, failedCustoms);
            if (!failedCustoms.isEmpty()) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} custom uniforms Amethyst could not read: {}",
                    name, failedCustoms);
            }

            float occlusion = 1.0F;
            var sources = new ArrayList<>(pack.stages);
            sources.addAll(Arrays.asList(pack.terrain, pack.water, pack.entities));
            for (var stage : sources) {
                if (stage != null) occlusion = PackTranslator.occlusionLevel(stage.fragment(), occlusion);
            }
            boolean separateAo = "true".equalsIgnoreCase(switches.getOrDefault("separateAo", "false").trim());
            String defines = defines() + PackTranslator.defineLines(pack.features) + (distant ? "#define DISTANT_HORIZONS\n" : "")
                + PackTranslator.occlusionDefines(separateAo, occlusion);
            for (var stage : pack.stages) {
                settings(stage.vertex());
                settings(stage.fragment());
                for (String source : new String[] {stage.vertex(), stage.fragment()}) {
                    if (source == null) {
                        continue;
                    }
                    var match = settingsMatch(MIPMAPPED, source, "MipmapEnabled");
                    while (match.find()) {
                        String buffer = PackTranslator.ALIASES.getOrDefault(match.group(1), match.group(1));
                        int index = Integer.parseInt(buffer.substring("colortex".length()));
                        if (index < mipmapped.length) {
                            mipmapped[index] = true;
                            mipmapsFor.computeIfAbsent(stage.name(), key -> new BitSet()).set(index);
                        }
                    }
                }
            }
            for (var stage : pack.prepareStages) {
                settings(stage.vertex());
                settings(stage.fragment());
            }
            pack.computes.values().forEach(list -> list.forEach(compute -> settings(compute.source())));
            for (var stage : new ShaderPack.Stage[] {pack.terrain, pack.water, pack.sky, pack.entities, pack.hand,
                    pack.weather, pack.clouds}) {
                if (stage != null) {
                    settings(stage.vertex());
                    settings(stage.fragment());
                }
            }
            var translated = new IdentityHashMap<ShaderPack.Stage,
                CompletableFuture<PackTranslator.Program>>();
            for (var stage : pack.stages) {
                if (stage.fragment() == null) continue;
                var mode = stage.name().equals("final") ? PackTranslator.Mode.FINAL : PackTranslator.Mode.FULLSCREEN;
                translated.put(stage, job.translate(stage, defines + volumeDefines(stage.name()), mode, customs));
            }
            // The buffer formats the pack declares are known now, so the passes that write them can be built.
            var skyClear = clearColors[0];
            String prepareDefines = pack.sky == null ? defines : defines + "#define AMETHYST_PACK_SKY "
                + (skyClear == null ? "vec4(fogColor, 1.0)" : String.format(Locale.ROOT,
                    "vec4(%s, %s, %s, %s)", skyClear.x, skyClear.y, skyClear.z, skyClear.w)) + "\n";
            prepare = compile("amethyst_prepare", PackTranslator.translate(null, PREPARE_FRAGMENT, prepareDefines, false),
                null, GpuFormat.R32_FLOAT);
            worldDepthCopy = compile("amethyst_world_depth", PackTranslator.translate(null, OPAQUE_DEPTH_FRAGMENT, defines,
                false), GpuFormat.R32_FLOAT, GpuFormat.R32_FLOAT);
            copy = compile("amethyst_copy", PackTranslator.translate(null, COPY_FRAGMENT, defines, true), mainFormat, null);
            compileComputes(pack, defines, customs);
            for (var stage : pack.prepareStages) {
                if (stage.fragment() == null) {
                    if (computes.containsKey(stage.name())) {
                        packPrepare.add(new Pass(stage.name(), null, null, new int[0], List.of(), Map.of()));
                    }
                    continue;
                }
                try {
                    var program = translateStage(stage,
                        defines + volumeDefines(stage.name()), PackTranslator.Mode.FULLSCREEN, customs, stage.version());
                    if (program.unsupportedSampler() != null) {
                        throw new IllegalStateException("it reads " + program.unsupportedSampler());
                    }
                    packPrepare.add(compile(stage.name(), program, null, null));
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} program {} failed: {}", name,
                        stage.name(), exception.getMessage());
                }
            }
            for (var stage : pack.stages) {
                if (stage.fragment() == null) {
                    // A pass with only compute programs.
                    if (computes.containsKey(stage.name())) {
                        passes.add(new Pass(stage.name(), null, null, new int[0], List.of(), Map.of()));
                    }
                    continue;
                }
                boolean isFinal = stage.name().equals("final");
                var program = translated.remove(stage).join();
                if (program.unsupportedSampler() != null) {
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Skipping {} of {}: it reads {}, which Amethyst does not"
                        + " provide yet", stage.name(), name, program.unsupportedSampler());
                    continue;
                }
                var pass = compile(stage.name(), program, isFinal ? mainFormat : null, null);
                if (isFinal) {
                    finalPass = pass;
                } else {
                    passes.add(pass);
                }
            }
            job.checkOpen();
            if (pack.sky != null) {
                var stage = pack.sky;
                try {
                    var program = translateStage(stage, defines + volumeDefines(stage.name()),
                        PackTranslator.Mode.SKY, customs, stage.version());
                    if (program.unsupportedSampler() != null) {
                        throw new IllegalStateException("it reads " + program.unsupportedSampler());
                    }
                    sky = compile(stage.name(), program, null, null, new DepthStencilState(
                        CompareOp.GREATER_THAN_OR_EQUAL, false));
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} sky program failed: {}", name,
                        exception.getMessage());
                }
            }
            if (pack.shadow != null) {
                var solid = pack.shadowPrograms.getOrDefault("shadow_solid", pack.shadow);
                try {
                    packShadow = compileShadow(solid, "", 8, PackTranslator.Mode.SHADOW, defines, customs);
                    wantsShadow = true;
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} shadow program failed: {}", name,
                        exception.getMessage());
                }
                if (packShadow != null) {
                    // Iris's stage numbers: cut-out terrain 10, translucent 17, entities 11, block entities 12.
                    packShadowCutout = shadowProgram(pack, "shadow_cutout", solid, "_cutout", 10,
                        PackTranslator.Mode.SHADOW, defines, customs);
                    if (!"false".equalsIgnoreCase(switches.getOrDefault("shadowTranslucent", "true").trim())) {
                        packShadowWater = shadowProgram(pack, "shadow_water", solid, "_water", 17,
                            PackTranslator.Mode.SHADOW, defines, customs);
                    }
                    // As in Iris, shadowPlayer only counts when shadowEntities is off: the player is an entity too.
                    boolean all = !"false".equalsIgnoreCase(switches.getOrDefault("shadowEntities", "true").trim());
                    if (all || "true".equalsIgnoreCase(switches.getOrDefault("shadowPlayer", "false").trim())) {
                        packShadowEntities = shadowProgram(pack, "shadow_entities", null, "_entities", 11,
                            PackTranslator.Mode.SHADOW_ENTITY, defines, customs);
                        entityShadows = all && packShadowEntities != null;
                    }
                    if (!"false".equalsIgnoreCase(switches.getOrDefault("shadowBlockEntities", "true").trim())) {
                        packShadowBlock = shadowProgram(pack, "shadow_block", null, "_block", 12,
                            PackTranslator.Mode.SHADOW_ENTITY, defines, customs);
                    }
                }
            }
            if (pack.waterStage() != null) {
                var stage = pack.waterStage();
                try {
                    var program = translateStage(stage, defines + volumeDefines(stage.name()),
                        PackTranslator.Mode.WATER, customs, stage.version());
                    if (program.unsupportedSampler() != null) {
                        throw new IllegalStateException("it reads " + program.unsupportedSampler());
                    }
                    water = compileTerrain(stage.name(), stage == pack.water ? "" : "_water_fallback",
                        program, PackTranslator.Mode.WATER, null);
                    if (distant && PackTranslator.missesDistantFloor(stage.fragment())) {
                        waterFloor = compile("amethyst_water_floor", PackTranslator.translate(null, WATER_FLOOR_FRAGMENT,
                            defines, false), GpuFormat.R32_FLOAT, null);
                    }
                    redepth = compile("amethyst_redepth", PackTranslator.translate(null, REDEPTH_FRAGMENT,
                        defines + "#define AMETHYST_AFTER_WATER\n", false),
                        GpuFormat.R32_FLOAT, null);
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} water program failed: {}", name,
                        exception.getMessage());
                }
            }
            uniforms.blockIds = PackBlockIds.parse(pack.blockProperties);
            var blockRules = PackBlockIds.rules(pack.blockProperties);
            var blockUsers = PackBlockIds.users();
            job.upload(() -> buildBlockIds(uniforms.blockIds, blockRules, blockUsers));
            if (pack.entities != null) {
                entities = compileWorld(pack.entities, PackTranslator.Mode.ENTITY, defines, customs);
                // As in Iris, see-through entities (players among them) use the pack's own program for them when it
                // has one. Lit in the forward way, it writes its color where the entity program only writes material
                // data for the deferred programs, which left Bliss's and Hysteria's players black or see-through.
                var entitiesSeeThrough = pack.firstOf("gbuffers_entities_translucent");
                entitiesAfterDeferred = entitiesSeeThrough != null
                    || "true".equalsIgnoreCase(pack.directives.switches.getOrDefault("separateEntityDraws", "false").trim());
                var translucent = entitiesSeeThrough != null ? entitiesSeeThrough : pack.entities;
                entitiesTranslucent = compileWorld(translucent, PackTranslator.Mode.ENTITY_TRANSLUCENT, defines, customs);
                if (entitiesTranslucent != null) {
                    var marking = compileWorld(translucent, PackTranslator.Mode.ENTITY_TRANSLUCENT, defines, customs,
                        EntityDraws.Kind.COPLANAR_MARKING, "_coplanar_marking");
                    if (marking != null) drawPasses.put(EntityDraws.Kind.COPLANAR_MARKING, marking);
                }
            }
            if (pack.weather != null) {
                weather = compileWorld(pack.weather, PackTranslator.Mode.WEATHER, defines, customs);
            }
            hideClouds = pack.hidesClouds;
            // The draws Iris gives programs of their own, each falling back as Iris does.
            Object[][] extras = {
                {EntityDraws.Kind.PARTICLE, PackTranslator.Mode.PARTICLES,
                    new String[] {"gbuffers_particles", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.PARTICLE_TRANSLUCENT, PackTranslator.Mode.PARTICLES_TRANSLUCENT,
                    new String[] {"gbuffers_particles_translucent", "gbuffers_particles", "gbuffers_textured_lit",
                        "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.CELESTIAL, PackTranslator.Mode.CELESTIAL,
                    new String[] {"gbuffers_skytextured", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.BEACON, PackTranslator.Mode.BEACON,
                    new String[] {"gbuffers_beaconbeam", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.BEACON_TRANSLUCENT, PackTranslator.Mode.BEACON,
                    new String[] {"gbuffers_beaconbeam", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.GLINT, PackTranslator.Mode.GLINT,
                    new String[] {"gbuffers_armor_glint", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.GLINT_SHARED, PackTranslator.Mode.GLINT_SHARED,
                    new String[] {"gbuffers_armor_glint", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.EYES, PackTranslator.Mode.EYES,
                    new String[] {"gbuffers_spidereyes", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.BLOCK, PackTranslator.Mode.BLOCK,
                    new String[] {"gbuffers_block", "gbuffers_terrain"}},
                {EntityDraws.Kind.CLOUDS, PackTranslator.Mode.CLOUDS,
                    new String[] {"gbuffers_clouds", "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.DAMAGED, PackTranslator.Mode.DAMAGED,
                    new String[] {"gbuffers_damagedblock", "gbuffers_terrain", "gbuffers_textured_lit",
                        "gbuffers_textured", "gbuffers_basic"}},
                {EntityDraws.Kind.LINES, PackTranslator.Mode.LINE, new String[] {"gbuffers_line", "gbuffers_basic"}},
            };
            for (var extra : extras) {
                var kind = (EntityDraws.Kind) extra[0];
                if (kind == EntityDraws.Kind.CLOUDS && hideClouds) {
                    continue;
                }
                var stage = pack.firstOf((String[]) extra[2]);
                if (stage != null) {
                    var pass = compileWorld(stage, (PackTranslator.Mode) extra[1], defines, customs, kind,
                        "_" + kind.name().toLowerCase(Locale.ROOT));
                    if (pass != null) {
                        drawPasses.put(kind, pass);
                    }
                }
            }
            if (pack.hand != null) {
                hand = compileWorld(pack.hand, PackTranslator.Mode.ENTITY, defines, customs);
                var handWater = pack.firstOf("gbuffers_hand_water");
                handTranslucent = compileWorld(handWater != null ? handWater : pack.hand,
                    PackTranslator.Mode.ENTITY_TRANSLUCENT, defines, customs, EntityDraws.Kind.TRANSLUCENT, "_hand");
                if (hand != null) {
                    handDepth = compile("amethyst_handdepth", PackTranslator.translate(null, HAND_DEPTH_FRAGMENT, defines,
                        false), GpuFormat.R32_FLOAT, null);
                    handOcclude = compile("amethyst_handocclude", PackTranslator.translate(null, HAND_OCCLUDE_FRAGMENT,
                        defines, false), mainFormat, null, new DepthStencilState(
                        CompareOp.ALWAYS_PASS, true));
                }
            }
            if (pack.terrain != null) {
                var stage = pack.terrain;
                try {
                    var program = translateStage(stage, defines + volumeDefines(stage.name()),
                        PackTranslator.Mode.TERRAIN, customs, stage.version());
                    if (program.unsupportedSampler() != null) {
                        throw new IllegalStateException("it reads " + program.unsupportedSampler());
                    }
                    terrain = compileTerrain(stage.name(), program, PackTranslator.Mode.TERRAIN);
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    // The full-screen programs still run on the game's own image.
                    LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} terrain program failed: {}", name,
                        exception.getMessage());
                }
                var dhTerrain = distant ? pack.programs.get("dh_terrain") : null;
                if (dhTerrain != null) {
                    // The pack's own program for distant terrain, as it runs for Distant Horizons in Iris.
                    try {
                        var program = translateStage(dhTerrain,
                            defines + volumeDefines(dhTerrain.name()), PackTranslator.Mode.DH_TERRAIN, customs,
                            dhTerrain.version());
                        if (program.unsupportedSampler() == null) {
                            lod = compileTerrain(dhTerrain.name(), "", program, PackTranslator.Mode.DH_TERRAIN,
                                HorizonPipeline.VOXEL_PIPELINE);
                            lodFar = compileFar(dhTerrain.name(), "", program, PackTranslator.Mode.DH_TERRAIN,
                                HorizonPipeline.VOXEL_PIPELINE);
                            ownDistant = lod != null && distantDepth(PackTranslator.Mode.DH_TERRAIN, program);
                            dhPrograms = lod != null;
                        }
                    } catch (RuntimeException exception) {
                        job.propagateCancellation(exception);
                        LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} dh_terrain failed: {}", name,
                            exception.getMessage());
                    }
                }
                if (lod == null && distant) try {
                    // Distant terrain gets the pack's look too, so it is lit like the terrain around it.
                    var program = translateStage(stage,
                        defines + volumeDefines(stage.name()), PackTranslator.Mode.LOD, customs, stage.version());
                    if (program.unsupportedSampler() == null) {
                        lod = compileTerrain(stage.name(), "_distant", program, PackTranslator.Mode.LOD,
                            HorizonPipeline.VOXEL_PIPELINE);
                        lodFar = compileFar(stage.name(), "_distant", program, PackTranslator.Mode.LOD,
                            HorizonPipeline.VOXEL_PIPELINE);
                        ownDistant = lod != null && distantDepth(PackTranslator.Mode.LOD, program);
                    }
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} cannot draw distant terrain: {}",
                        name, exception.getMessage());
                }
            }
            if (water != null) {
                compileDistantWater(pack, defines, customs);
            }
            if (wantsShadow) {
                job.upload(this::buildShadow);
            }

            kinds.addAll(drawPasses.keySet());
            if (entitiesTranslucent != null) {
                kinds.add(EntityDraws.Kind.TRANSLUCENT);
            }
            if (weather != null) {
                kinds.add(EntityDraws.Kind.WEATHER);
            }
            smoothCount = PackTranslator.smoothed(customs);
            if (smoothCount > 0) {
                smoothPass = compile("amethyst_smooth_values", PackTranslator.smoothing(defines, customs), GpuFormat.R32_FLOAT,
                    null);
            }
            if (needsFocus) {
                String rate = Float.toString(10.0F / Math.max(0.0001F, focusHalfLife));
                focusPass = compile("amethyst_focus_history", PackTranslator.translate(null, FOCUS_FRAGMENT,
                    defines + "#define AMETHYST_FOCUS_RATE " + rate + "\n", false), GpuFormat.R32_FLOAT, null);
            }
            entityIds = PackBlockIds.parse(pack.entityProperties, "entity.");
            uniforms.itemIds = PackBlockIds.parse(pack.itemProperties, "item.");

        }

        /**
         * Compiles the program for distant water: the pack's dh_water when its dh_terrain draws distant terrain, else its
         * water program. Runs after the terrain programs, which decide whether the pack's dh programs are used.
         */
        private void compileDistantWater(ShaderPack pack, String defines, List<PackTranslator.Custom> customs) {
            var stage = pack.waterStage();
            var dhWater = dhPrograms ? pack.distantWaterStage() : null;
            // Cursed Fog's near water gets its fog from a full-screen program, which leaves distant water out.
            boolean ownFog = dhWater != null && dhWater.fragment().contains(PackPreprocessor.NEAR_FOG);
            String fade = "#define AMETHYST_WATER_FADE " + (dhWater != null
                && PackTranslator.fadesWater(stage.fragment(), dhWater.fragment()) ? 1 : 0) + "\n";
            String tint = dhWater != null && PackTranslator.sharesWaterTint(stage.fragment(), dhWater.fragment())
                ? "#define AMETHYST_WATER_TINT\n" : "";
            if (dhWater != null && !ownFog) {
                lodWaterInside = compileLodWater(pack, stage, defines + "#define AMETHYST_WATER_INSIDE\n" + fade, customs,
                    false);
            }
            if (dhWater != null) {
                try {
                    var program = translateStage(dhWater, defines + tint + (lodWaterInside == null ? ""
                        : "#define AMETHYST_WATER_OUTSIDE\n" + fade) + volumeDefines(dhWater.name()), PackTranslator.Mode.DH_WATER, customs,
                        dhWater.version());
                    if (program.unsupportedSampler() == null) {
                        String suffix = dhWater.name().equals("dh_water") ? "" : "_water_fallback";
                        lodWater = compileTerrain(dhWater.name(), suffix, program, PackTranslator.Mode.DH_WATER,
                            HorizonPipeline.VOXEL_CLEAR_PIPELINE);
                        lodWaterFar = compileFar(dhWater.name(), suffix, program, PackTranslator.Mode.DH_WATER,
                            HorizonPipeline.VOXEL_CLEAR_PIPELINE);
                    } else {
                        LoggerFactory.getLogger("Amethyst Renderer").warn(
                            "Shader pack {} dh_water reads {}, which Amethyst cannot give it", name,
                            program.unsupportedSampler());
                    }
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} dh_water failed: {}", name,
                        exception.getMessage());
                }
            }
            if (lodWater == null) lodWaterInside = null;
            if (lodWater == null && !dhPrograms && distant) {
                lodWater = compileLodWater(pack, stage, defines, customs, true);
            }
        }

        /** A distant program for the land past the blocks too, or null: distant terrain then ends with the blocks. */
        private Pass compileFar(String program, String suffix, PackTranslator.Program translated,
                PackTranslator.Mode mode, RenderPipeline vanilla) {
            var far = PackTranslator.far(translated);
            if (far == null) return null;
            try {
                return compileTerrain(program, suffix + "_far", far, mode, vanilla);
            } catch (RuntimeException exception) {
                job.propagateCancellation(exception);
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} draws no land past 2,048 chunks: {}",
                    name, exception.getMessage());
                return null;
            }
        }

        /** Distant water drawn with the pack's own water program, or null if it cannot be. */
        private Pass compileLodWater(ShaderPack pack, ShaderPack.Stage stage, String defines,
                List<PackTranslator.Custom> customs, boolean far) {
            try {
                Integer waterId = PackBlockIds.parse(pack.blockProperties).get("water");
                var program = translateStage(stage, defines
                    + volumeDefines(stage.name()) + (waterId == null ? "" : "#define AMETHYST_DISTANT_WATER_ID "
                    + waterId + "\n"), PackTranslator.Mode.LOD_WATER, customs, stage.version());
                if (program.unsupportedSampler() == null) {
                    String suffix = stage == pack.water ? "_distant" : "_distant_water_fallback";
                    if (far) {
                        lodWaterFar = compileFar(stage.name(), suffix, program, PackTranslator.Mode.LOD_WATER,
                            HorizonPipeline.VOXEL_CLEAR_PIPELINE);
                    }
                    return compileTerrain(stage.name(), suffix, program, PackTranslator.Mode.LOD_WATER,
                        HorizonPipeline.VOXEL_CLEAR_PIPELINE);
                }
            } catch (RuntimeException exception) {
                job.propagateCancellation(exception);
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} cannot draw distant water: {}",
                    name, exception.getMessage());
            }
            return null;
        }

        private static final Pattern RESOLUTION = Pattern.compile(
            "const\\s+int\\s+shadowMapResolution\\s*=\\s*(\\d+)");
        private static final Pattern NOISE_SIZE = Pattern.compile(
            "const\\s+int\\s+noiseTextureResolution\\s*=\\s*(\\d{1,5})\\s*;");
        private int noiseSize = 256;
        private static final Pattern DISTANCE = Pattern.compile(
            "const\\s+float\\s+shadowDistance\\s*=\\s*(\\d+(?:\\.\\d*)?)");
        private static final Pattern ROTATION = Pattern.compile(
            "const\\s+float\\s+sunPathRotation\\s*=\\s*(-?\\d+(?:\\.\\d*)?)");
        private static final Pattern FOCUS_HALF_LIFE = Pattern.compile(
            "(?m)^\\h*const\\s+float\\s+centerDepthHalflife\\s*=\\s*([0-9.]+(?:[eE][+-]?\\d+)?)\\s*[fF]?\\s*;");
        private static final Pattern EYE_HALF_LIFE = Pattern.compile(
            "(?m)^\\h*const\\s+float\\s+eyeBrightnessHalflife\\s*=\\s*(\\d+(?:\\.\\d*)?)\\s*[fF]?\\s*;");

        /**
         * The blending a program's output uses: {@code blend.<program>.colortexN}, then {@code blend.<program>}, then
         * the given default. "off" turns it off; four factors set color and alpha blending.
         */
        private Optional<BlendFunction> blendFor(String program, int target,
                Optional<BlendFunction> fallback) {
            String value = blends.get(program + ".colortex" + target);
            if (value == null) {
                value = blends.get(program);
            }
            if (value == null) {
                return fallback;
            }
            if (value.equalsIgnoreCase("off")) {
                return Optional.empty();
            }
            var words = value.split("\\s+");
            try {
                var factors = new BlendFactor[4];
                for (int i = 0; i < 4; i++) {
                    factors[i] = BlendFactor.valueOf(
                        words[Math.min(i, words.length - 1)].toUpperCase(Locale.ROOT));
                }
                if (words.length == 2) {
                    factors[2] = factors[0];
                    factors[3] = factors[1];
                }
                return Optional.of(new BlendFunction(factors[0], factors[1],
                    factors[2], factors[3]));
            } catch (IllegalArgumentException exception) {
                return fallback;
            }
        }

        /**
         * Sets the color targets for the first blend group, where the buffers of other groups are not written, and
         * returns the blends of the other groups, for {@link #extraPipelines}.
         */
        private List<Optional<BlendFunction>> setTargets(RenderPipeline.Builder builder,
                List<Optional<BlendFunction>> blends, GpuFormat[] formats, int[] masks) {
            var groups = new ArrayList<>(new LinkedHashSet<>(blends));
            setGroup(builder, blends, formats, masks, groups.isEmpty() ? Optional.empty() : groups.get(0));
            return groups.isEmpty() ? List.of() : groups.subList(1, groups.size());
        }

        private static void setGroup(RenderPipeline.Builder builder, List<Optional<BlendFunction>> blends,
                GpuFormat[] formats, int[] masks, Optional<BlendFunction> group) {
            for (int i = 0; i < blends.size(); i++) {
                builder.withColorTargetState(i, GamePipelines.target(group, formats[i],
                    blends.get(i).equals(group) ? masks[i] : ColorTargetState.WRITE_NONE));
            }
        }

        /** Builds one more pipeline for each further blend group; see {@link Pass}. */
        private List<CompiledRenderPipeline> extraPipelines(String program, RenderPipeline.Builder builder,
                List<Optional<BlendFunction>> blends, GpuFormat depthFormat, GpuFormat[] formats, int[] masks,
                List<Optional<BlendFunction>> others) {
            var extra = new ArrayList<CompiledRenderPipeline>();
            if (others.isEmpty()) {
                return extra;
            }
            // Later draws cover the same surfaces the first one did: they pass where its depth is and write none,
            // or a draw that writes depth would hide its own second half.
            var depth = builder.build().getDepthStencilState();
            if (depth != null && depth.writeDepth()) {
                var test = switch (depth.depthTest()) {
                    case LESS_THAN -> CompareOp.LESS_THAN_OR_EQUAL;
                    case GREATER_THAN -> CompareOp.GREATER_THAN_OR_EQUAL;
                    default -> depth.depthTest();
                };
                builder.withDepthStencilState(new DepthStencilState(test, false, depth.depthBiasScaleFactor(),
                    depth.depthBiasConstant()));
            }
            for (var group : others) {
                setGroup(builder, blends, formats, masks, group);
                var compiled = job.compile(builder.build(), depthFormat, formats);
                if (compiled == null) {
                    throw new IllegalStateException(program + " did not compile, see the log");
                }
                extra.add(compiled);
            }
            builder.withDepthStencilState(Optional.ofNullable(depth));
            if (!extra.isEmpty()) {
                LoggerFactory.getLogger("Amethyst Renderer").info(
                    "Shader pack program {} blends its buffers {} ways; it is drawn once for each", program,
                    extra.size() + 1);
            }
            return extra;
        }

        /** Reads the shadow settings packs declare as constants, such as {@code shadowMapResolution}. */
        private static final Pattern FORMAT = Pattern.compile(
            "const\\s+int\\s+(colortex\\d+|gcolor|gdepth|gnormal|composite|gaux[1-4])Format\\s*=\\s*(\\w+)");
        private static final Pattern KEEP = Pattern.compile(
            "const\\s+bool\\s+(colortex\\d+|gcolor|gdepth|gnormal|composite|gaux[1-4])Clear\\s*=\\s*false");
        private static final Pattern CLEAR_COLOR = Pattern.compile(
            "const\\s+vec4\\s+(colortex\\d+|gcolor|gdepth|gnormal|composite|gaux[1-4])ClearColor\\s*=\\s*vec4\\s*\\(([^)]*)\\)");
        /** Buffers the pack keeps from frame to frame, by const bool colortexNClear = false. */
        final boolean[] keep = new boolean[16];
        /** The color each buffer is cleared to each frame, by const vec4 colortexNClearColor, or null for the default. */
        final Vector4f[] clearColors = new Vector4f[16];
        /** The format each buffer was declared with, by const int colortexNFormat, as OptiFine reads it. */
        final String[] formats = new String[16];
        /** Buffers declared without alpha: their alpha stays 1, as it reads in OpenGL. */
        final boolean[] alphaless = new boolean[16];

        /** Reads the arguments of vec4(...): one number for all four parts, or four; null for anything else. */
        static Vector4f clearColor(String arguments) {
            try {
                var parts = arguments.split(",");
                var values = new float[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    values[i] = Float.parseFloat(parts[i].trim().replaceAll("[fF]$", ""));
                }
                return parts.length == 1 ? new Vector4f(values[0]) : parts.length == 4
                    ? new Vector4f(values[0], values[1], values[2], values[3]) : null;
            } catch (NumberFormatException exception) {
                return null;
            }
        }

        private GpuFormat formatOf(int buffer) {
            var format = buffer < formats.length ? PackFormats.bufferFormat(formats[buffer]) : null;
            if (buffer < alphaless.length) {
                alphaless[buffer] = formats[buffer] != null && format != null && formats[buffer].startsWith("RGB")
                    && !formats[buffer].startsWith("RGBA") && !formats[buffer].startsWith("RGB10_A2");
            }
            return format != null ? format : GpuFormat.RGBA16_FLOAT;
        }

        private int maskOf(int buffer) {
            formatOf(buffer);
            return buffer < alphaless.length && alphaless[buffer] ? ColorTargetState.WRITE_COLOR
                : ColorTargetState.WRITE_ALL;
        }

        private static java.util.regex.Matcher settingsMatch(Pattern spec, String text, String mandatory) {
            return spec.matcher(ShaderPack.FAST_SOURCE && !text.contains(mandatory) ? "" : text);
        }
        private void settings(String source) {
            if (source == null) {
                return;
            }
            var declared = settingsMatch(FORMAT, source, "Format");
            while (declared.find()) {
                String buffer = PackTranslator.ALIASES.getOrDefault(declared.group(1), declared.group(1));
                if (buffer.startsWith("colortex")) {
                    int index = Integer.parseInt(buffer.substring("colortex".length()));
                    if (index < formats.length) {
                        formats[index] = declared.group(2);
                    }
                }
            }
            var kept = settingsMatch(KEEP, source, "Clear");
            while (kept.find()) {
                String buffer = PackTranslator.ALIASES.getOrDefault(kept.group(1), kept.group(1));
                if (buffer.startsWith("colortex")) {
                    int index = Integer.parseInt(buffer.substring("colortex".length()));
                    if (index < keep.length) {
                        keep[index] = true;
                    }
                }
            }
            var cleared = settingsMatch(CLEAR_COLOR, source, "ClearColor");
            while (cleared.find()) {
                String buffer = PackTranslator.ALIASES.getOrDefault(cleared.group(1), cleared.group(1));
                var color = clearColor(cleared.group(2));
                if (buffer.startsWith("colortex") && color != null) {
                    int index = Integer.parseInt(buffer.substring("colortex".length()));
                    if (index < clearColors.length) {
                        clearColors[index] = color;
                    }
                }
            }
            var size = settingsMatch(NOISE_SIZE, source, "noiseTextureResolution");
            if (size.find()) noiseSize = Math.clamp(Integer.parseInt(size.group(1)), 1, 4096);
            var match = settingsMatch(RESOLUTION, source, "shadowMapResolution");
            if (match.find()) {
                uniforms.shadowResolution = Math.clamp(Integer.parseInt(match.group(1)), 256, 8192);
            }
            match = settingsMatch(DISTANCE, source, "shadowDistance");
            if (match.find()) {
                uniforms.shadowDistance = Math.clamp(Float.parseFloat(match.group(1)), 16.0F, 1024.0F);
            }
            match = settingsMatch(ROTATION, source, "sunPathRotation");
            if (match.find()) {
                uniforms.sunPathRotation = Float.parseFloat(match.group(1));
            }
            match = settingsMatch(EYE_HALF_LIFE, source, "eyeBrightnessHalflife");
            if (match.find()) {
                uniforms.eyeBrightnessHalflife = Float.parseFloat(match.group(1));
            }
            match = settingsMatch(FOCUS_HALF_LIFE, source, "centerDepthHalflife");
            if (match.find()) {
                try { float value = Float.parseFloat(match.group(1)); if (Float.isFinite(value) && value >= 0) focusHalfLife = value; }
                catch (NumberFormatException ignored) { /* Not a recognized numeric directive. */ }
            }
            uniforms.readWeatherSettings(source);
        }

        /**
         * Finds what the pack reads and writes outside the game's pipelines (images, storage buffers, color buffers
         * as images, compute programs) and makes Amethyst's storage for them.
         */
        private void buildStorage(ShaderPack pack) {
            var sources = new ArrayList<String>();
            for (var list : List.of(pack.stages, pack.prepareStages, new ArrayList<>(pack.programs.values()))) {
                for (var stage : list) {
                    sources.add(stage.vertex());
                    sources.add(stage.fragment());
                }
            }
            pack.computes.values().forEach(list -> list.forEach(compute -> sources.add(compute.source())));
            boolean images = false;
            for (String source : sources) {
                if (source == null) {
                    continue;
                }
                if (ShaderPack.FAST_SOURCE && !source.contains("colorimg")) continue;
                var match = COLOR_IMAGE.matcher(source);
                while (match.find()) {
                    int index = Integer.parseInt(match.group(1));
                    if (index < storageColors.length) {
                        storageColors[index] = true;
                        used[index] = true;
                        images = true;
                    }
                }
                if (source.contains("shadowcolorimg")) {
                    storageShadowColors = true;
                    images = true;
                }
            }
            setupPasses = pack.setupPasses;
            beginPasses = pack.beginPasses;
            shadowcompPasses = pack.shadowcompPasses;
            indirect = pack.directives.indirect;
            if (!images && pack.directives.images.isEmpty() && pack.directives.buffers.isEmpty()
                    && pack.computes.isEmpty()) {
                return;
            }
            storage = PackStorage.create(new ArrayList<>(pack.directives.images.values()),
                new ArrayList<>(pack.directives.buffers.values()));
            if (storage == null) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} uses compute programs or images, which"
                    + " Amethyst runs on Vulkan only", name);
                return;
            }
            storage.boundViews(this::storageViews);
            if (!pack.directives.images.isEmpty() || !pack.directives.buffers.isEmpty()) {
                LoggerFactory.getLogger("Amethyst Renderer").info("Shader pack {} images {} and storage buffers {}", name,
                    pack.directives.images.keySet(), pack.directives.buffers.keySet());
            }
        }

        /** The views colorimg0-15 and shadowcolorimg0-1 are right now: the sides programs read. */
        private long[] storageViews() {
            long[] out = new long[18];
            for (int i = 0; i < 16 && i < views.length; i++) {
                if (storageMade[i] && views[i][read[i]] != null) {
                    out[i] = PackStorage.viewHandle(views[i][read[i]]);
                }
            }
            if (storageShadowColors && shadowColorView != null) {
                out[16] = PackStorage.viewHandle(shadowColorView);
                out[17] = PackStorage.viewHandle(shadowColor1View);
            }
            return out;
        }

        /**
         * Translates a pack program. A world program with a geometry program runs it as a geometry stage where the GPU
         * has one, else with a pass-through geometry program folded into its vertex program.
         */
        private PackTranslator.Program translateStage(ShaderPack.Stage stage, String defines, PackTranslator.Mode mode,
                List<PackTranslator.Custom> customs, int version) {
            job.checkOpen();
            if (stage.geometry() == null || !mode.world()) {
                return PackTranslator.translate(stage.vertex(), stage.fragment(), defines, mode, customs, version);
            }
            if (geometryStage) {
                try {
                    return PackTranslator.translate(stage.vertex(), stage.geometry(), stage.fragment(), defines, mode,
                        customs, version);
                } catch (RuntimeException exception) {
                    job.propagateCancellation(exception);
                    if (stage.folded() == null) {
                        throw exception;
                    }
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Geometry program of {} failed, folding it: {}",
                        stage.name(), exception.getMessage());
                }
            }
            if (stage.folded() != null) {
                return PackTranslator.translate(stage.folded(), stage.fragment(), defines, mode, customs, version);
            }
            throw new IllegalStateException("its geometry program adds or moves vertices, and this GPU has no geometry"
                + " stage");
        }

        /** Compiles the pack's compute programs, which need Amethyst's storage. */
        private void compileComputes(ShaderPack pack, String defines, List<PackTranslator.Custom> customs) {
            if (storage == null) {
                return;
            }
            for (var entry : pack.computes.entrySet()) {
                var list = new ArrayList<ComputePass>();
                for (var compute : entry.getValue()) {
                    try {
                        var program = PackTranslator.translateCompute(compute.source(),
                            defines + volumeDefines(compute.name()), customs, compute.version());
                        if (program.unsupportedSampler() != null) {
                            throw new IllegalStateException("it uses " + program.unsupportedSampler());
                        }
                        var compiled = job.gpu(() -> storage.compile(compute.name(), program.fragment(),
                            PackTranslator.workGroups(compute.source()), PackTranslator.workGroupsRender(compute.source())));
                        needsFocus |= compiled.samplers.contains(PackTranslator.FOCUS_SAMPLER);
                        for (var sampler : compiled.samplers) {
                            wantsShadow |= SHADOW_DEPTH.contains(sampler) || SHADOW_COLOR.contains(sampler);
                            if (sampler.matches("colortex\\d+")) {
                                int index = Integer.parseInt(sampler.substring(8));
                                if (index < used.length) {
                                    used[index] = true;
                                }
                            }
                        }
                        list.add(new ComputePass(compiled, new Pass(compute.name(), null, null, new int[0],
                            compiled.samplers, program.samplerTypes())));
                    } catch (RuntimeException exception) {
                        job.propagateCancellation(exception);
                        LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} compute program {} failed: {}",
                            name, compute.name(), exception.getMessage());
                    }
                }
                if (!list.isEmpty()) {
                    computes.put(entry.getKey(), list);
                }
            }
            if (!computes.isEmpty()) {
                LoggerFactory.getLogger("Amethyst Renderer").info("Shader pack {} compute programs: {}", name,
                    computes.keySet());
            }
        }

        /** Runs the compute programs of one pass, between render passes. */
        private void runComputes(String pass, boolean shadowSized) {
            var list = computes.get(pass);
            if (list == null || storage == null) {
                return;
            }
            PassTimings.mark(pass + " compute");
            for (var compute : list) {
                var bound = new HashMap<String, Object[]>();
                resolveSamplers(compute.pass(), null, null, (sampler, view, filter) -> bound.put(sampler,
                    new Object[] {view, filter}));
                int size = uniforms.shadowResolution;
                int[] groups = compute.compute().groups(shadowSized ? size : width, shadowSized ? size : height);
                storage.dispatch(compute.compute(), groups, bound, frame, indirect.get(compute.compute().name));
            }
        }

        private void buildShadow() {
            var terrain = GamePipelines.terrain();
            var layout = TerrainVertices.addTo(GamePipelines.sampler(BindGroupLayout.builder()
                .withUniform("AmethystShadow", UniformType.UNIFORM_BUFFER), "Sampler0"))
                .build();
            var builder = RenderPipeline.builder()
                .withBindGroupLayout(BindGroupLayouts.GLOBALS)
                .withBindGroupLayout(layout)
                .withLocation(SHADOW_SHADER)
                .withVertexShader(SHADOW_SHADER)
                .withFragmentShader(SHADOW_SHADER)
                .withPrimitiveTopology(terrain.getPrimitiveTopology())
                .withColorTargetState(0, GamePipelines.target(Optional.empty(), GpuFormat.R32_FLOAT,
                    ColorTargetState.WRITE_ALL))
                .withColorTargetState(1, GamePipelines.target(Optional.empty(), GpuFormat.RGBA8_UNORM,
                    ColorTargetState.WRITE_ALL))
                .withDepthStencilState(new DepthStencilState(
                    CompareOp.LESS_THAN_OR_EQUAL, true))
                .withCull(false);
            var bindings = GamePipelines.vertexFormats(terrain);
            for (int i = 0; i < bindings.size(); i++) {
                builder.withVertexBinding(i, bindings.get(i));
            }
            shadowPipeline = GamePipelines.compiled(builder.build(), GpuFormat.D32_FLOAT, GpuFormat.R32_FLOAT,
                GpuFormat.RGBA8_UNORM);
            if (shadowPipeline == null) {
                throw new IllegalStateException("The shadow program did not compile, see the log");
            }
            var device = RenderSystem.getDevice();
            int size = uniforms.shadowResolution;
            int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;
            int colorUsage = usage | (storage != null && storageShadowColors
                && PackStorage.storageCapable(GpuFormat.RGBA8_UNORM) ? PackStorage.STORAGE_USAGE : 0);
            shadowDepth = device.createTexture(() -> "Amethyst shadowtex0", usage, GpuFormat.R32_FLOAT, size, size, 1, 1);
            shadowDepthView = device.createTextureView(shadowDepth);
            shadowColor = device.createTexture(() -> "Amethyst shadowcolor0", colorUsage, GpuFormat.RGBA8_UNORM, size, size,
                1, 1);
            shadowColorView = device.createTextureView(shadowColor);
            shadowZ = device.createTexture(() -> "Amethyst shadow depth", usage | GpuTexture.USAGE_COPY_SRC,
                GpuFormat.D32_FLOAT, size, size, 1, 1);
            // shadowtex1: the shadow depth before translucent terrain, as Iris keeps it.
            shadowZOpaque = device.createTexture(() -> "Amethyst shadowtex1", GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_COPY_DST, GpuFormat.D32_FLOAT, size, size, 1, 1);
            shadowZOpaqueView = device.createTextureView(shadowZOpaque);
            shadowColor1 = device.createTexture(() -> "Amethyst shadowcolor1", colorUsage, GpuFormat.RGBA8_UNORM, size, size,
                1, 1);
            shadowColor1View = device.createTextureView(shadowColor1);
            shadowZView = device.createTextureView(shadowZ);
            shadowMatrix = device.createBuffer(() -> "Amethyst shadow matrix",
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 64);
        }

        /** Draws layers of this frame's terrain into the shadow map with one of the pack's shadow programs. */
        private void shadowTerrain(RenderPass pass, Pass program,
                ChunkSectionLayer... layers) {
            pass.setPipeline(program.compiled);
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("Projection", terrainProjection);
            pass.setUniform("TerrainUniform", terrainTransform);
            pass.setUniform(PackTranslator.BLOCK, frame);
            bindSamplers(pass, program, null, null);
            TerrainBatches.redrawShadow(pass, layers);
        }

        /** Draws terrain from the light into the shadow maps, including nearby off-screen casters. */
        private void renderShadow(CommandEncoder encoder) {
            if (packShadow != null && terrainTransform != null && terrainProjection != null) {
                // The pack's own shadow programs, which place and distort the map the way its lighting expects: each
                // kind of terrain with its own, as Iris draws them, solid, cut-out, entities, then translucent.
                var steps = new ArrayList<Object[]>();
                if (packShadowCutout == null || packShadowCutout == packShadow) {
                    steps.add(new Object[] {packShadow, null, new ChunkSectionLayer[] {ChunkSectionLayer.SOLID,
                        ChunkSectionLayer.CUTOUT}});
                } else {
                    steps.add(new Object[] {packShadow, null, new ChunkSectionLayer[] {ChunkSectionLayer.SOLID}});
                    steps.add(new Object[] {packShadowCutout, null, new ChunkSectionLayer[] {ChunkSectionLayer.CUTOUT}});
                }
                // Players' skins, cosmetics and other see-through models cast shadows like the rest, as in Iris.
                if (entityShadows && levelIds != null) {
                    steps.add(new Object[] {packShadowEntities, EntityDraws.Kind.OPAQUE, null, EntityDraws.LEVEL});
                    steps.add(new Object[] {packShadowEntities, EntityDraws.Kind.TRANSLUCENT, null, EntityDraws.LEVEL});
                }
                if (packShadowEntities != null && !EntityDraws.BODY.isEmpty()) {
                    for (var kind : new EntityDraws.Kind[] {EntityDraws.Kind.OPAQUE, EntityDraws.Kind.BLOCK,
                            EntityDraws.Kind.TRANSLUCENT}) {
                        steps.add(new Object[] {packShadowEntities, kind, null, EntityDraws.BODY});
                    }
                }
                if (packShadowBlock != null && levelIds != null) {
                    steps.add(new Object[] {packShadowBlock, EntityDraws.Kind.BLOCK, null, EntityDraws.LEVEL});
                }
                if (packShadowWater != null) {
                    steps.add(new Object[] {packShadowWater, null, new ChunkSectionLayer[] {ChunkSectionLayer.TRANSLUCENT}});
                }
                // Programs writing the same shadow buffers share a render pass; each buffer is cleared when first drawn.
                boolean[] cleared = new boolean[3];
                shadowTranslucentDrawn = false;
                for (int first = 0; first < steps.size(); ) {
                    int[] targets = ((Pass) steps.get(first)[0]).targets;
                    boolean translucent = steps.get(first)[2] instanceof ChunkSectionLayer[] layers
                        && layers[0] == ChunkSectionLayer.TRANSLUCENT;
                    if (translucent && cleared[2]) {
                        // shadowtex1 keeps the depth of everything but translucent terrain.
                        int size = shadowZ.getWidth(0);
                        encoder.copyTextureToTexture(shadowZ, shadowZOpaque, 0, 0, 0, 0, 0, size, size);
                        shadowTranslucentDrawn = true;
                    }
                    int last = first + 1;
                    while (last < steps.size() && !translucent
                            && Arrays.equals(((Pass) steps.get(last)[0]).targets, targets)
                            && !(steps.get(last)[2] instanceof ChunkSectionLayer[] next
                                && next[0] == ChunkSectionLayer.TRANSLUCENT)) {
                        last++;
                    }
                    var descriptor = RenderPassDescriptor.builder(() -> "Amethyst shadow programs");
                    for (int target : targets) {
                        descriptor.withColorAttachment(target == 0 ? shadowColorView : shadowColor1View,
                            cleared[target] ? Optional.empty() : Optional.of(new Vector4f(1.0F)));
                        cleared[target] = true;
                    }
                    descriptor.withDepthAttachment(shadowZView, cleared[2] ? OptionalDouble.empty()
                        : OptionalDouble.of(1.0));
                    cleared[2] = true;
                    PassTimings.mark("shadow " + ((Pass) steps.get(first)[0]).name + (last - first > 1 ? "+" + (last - first - 1) : ""));
                    try (var pass = encoder.createRenderPass(descriptor.build())) {
                        for (int i = first; i < last; i++) {
                            var step = steps.get(i);
                            var program = (Pass) step[0];
                            if (step[2] != null) {
                                shadowTerrain(pass, program, (ChunkSectionLayer[]) step[2]);
                            } else {
                                pass.setPipeline(program.compiled);
                                RenderSystem.bindDefaultUniforms(pass);
                                pass.setUniform(PackTranslator.BLOCK, frame);
                                boolean body = step[3] == EntityDraws.BODY;
                                drawRecorded(pass, program, body ? EntityDraws.BODY : EntityDraws.LEVEL,
                                    body ? bodyIds : levelIds, (EntityDraws.Kind) step[1]);
                            }
                        }
                    }
                    first = last;
                }
                return;
            }
            var matrix = new Matrix4f(uniforms.shadowProjection).mul(uniforms.shadowView);
            shadowData.clear();
            matrix.get(shadowData);
            encoder.writeToBuffer(shadowMatrix.slice(), shadowData);
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst shadow")
                .withColorAttachment(shadowDepthView, Optional.of(new Vector4f(1.0F)))
                .withColorAttachment(shadowColorView, Optional.of(new Vector4f(1.0F)))
                .withDepthAttachment(shadowZView, OptionalDouble.of(1.0));
            var atlas = GameTextures.blocks();
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                pass.setPipeline(shadowPipeline);
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("AmethystShadow", shadowMatrix.slice());
                GamePipelines.texture(pass, "Sampler0", atlas, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                TerrainBatches.redrawShadow(pass, ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT);
            }
        }

        private static String defines() {
            return PackTranslator.defineLines(standardDefines());
        }

        private Pass compile(String program, PackTranslator.Program translated, GpuFormat format, GpuFormat second) {
            return compile(program, translated, format, second, null);
        }

        private Pass compile(String program, PackTranslator.Program translated, GpuFormat format, GpuFormat second,
                DepthStencilState depthState) {
            needsFocus |= translated.samplers().contains(PackTranslator.FOCUS_SAMPLER);
            var id = Identifier.fromNamespaceAndPath("amethyst_renderer",
                prefix + program);
            SOURCES.put(id, new String[] {translated.vertex(), translated.fragment()});
            PackGeometry.register(id.toString(), translated.geometry());
            var layout = BindGroupLayout.builder().withUniform(PackTranslator.BLOCK, UniformType.UNIFORM_BUFFER);
            for (var sampler : translated.samplers()) {
                GamePipelines.sampler(layout, sampler);
            }
            var builder = RenderPipeline.builder()
                .withBindGroupLayout(layout.build())
                .withLocation(id)
                .withVertexShader(id)
                .withFragmentShader(id)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withDepthStencilState(Optional.ofNullable(depthState))
                .withCull(false);
            int[] targets = translated.targets();
            var blends = new ArrayList<Optional<BlendFunction>>();
            var formats = new GpuFormat[targets.length];
            var masks = new int[targets.length];
            for (int i = 0; i < targets.length; i++) {
                formats[i] = i >= 1 && second != null ? second : format != null ? format : formatOf(targets[i]);
                masks[i] = format == null && !(i >= 1 && second != null) ? maskOf(targets[i]) : ColorTargetState.WRITE_ALL;
                blends.add(format == null && second == null ? blendFor(program, targets[i], Optional.empty())
                    : Optional.empty());
                if (targets[i] < used.length) {
                    used[targets[i]] = true;
                }
            }
            var otherBlends = setTargets(builder, blends, formats, masks);
            for (var sampler : translated.samplers()) {
                if (sampler.startsWith("colortex")) {
                    int index = Integer.parseInt(sampler.substring(8));
                    if (index < used.length) {
                        used[index] = true;
                    }
                }
            }
            var pipeline = builder.build();
            var compiled = job.compile(pipeline, depthState == null ? null : GpuFormat.D32_FLOAT, formats);
            if (compiled == null) {
                LoggerFactory.getLogger("Amethyst Renderer").error("Translated {} vertex shader:\n{}", program,
                    translated.vertex());
                LoggerFactory.getLogger("Amethyst Renderer").error("Translated {} fragment shader:\n{}", program,
                    translated.fragment());
                throw new IllegalStateException(program + " did not compile, see the log");
            }
            for (var sampler : translated.samplers()) {
                wantsShadow |= SHADOW_DEPTH.contains(sampler) || SHADOW_COLOR.contains(sampler);
            }
            return new Pass(program, pipeline, compiled, targets, translated.samplers(), translated.samplerTypes(),
                extraPipelines(program, builder, blends, depthState == null ? null : GpuFormat.D32_FLOAT, formats,
                    masks, otherBlends), null);
        }

        private void buildBlockIds(Map<String, Integer> ids, Map<String, List<PackBlockIds.Rule>> rules,
                Map<Identifier, List<BlockState>> users) {
            var atlas = GameTextures.blockAtlas();
            if (atlas == null) {
                return;
            }
            try (var image = PackBlockIds.build(atlas, ids, rules, users)) {
                var device = RenderSystem.getDevice();
                blockIds = device.createTexture(() -> "Amethyst block ids", GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, image.getWidth(), image.getHeight(), 1, 1);
                blockIdsView = device.createTextureView(blockIds);
                GameTextures.write(blockIds, image);
            }
        }

        /** Translates and compiles one world program, or logs why it cannot run and returns null. */
        private Pass compileWorld(ShaderPack.Stage stage, PackTranslator.Mode mode, String defines,
                List<PackTranslator.Custom> customs) {
            return compileWorld(stage, mode, defines, customs, null, mode == PackTranslator.Mode.ENTITY_TRANSLUCENT
                ? "_translucent" : mode == PackTranslator.Mode.WEATHER ? "_weather" : "");
        }

        /**
         * Translates and compiles one world program for a kind of recorded draw, whose game pipeline gives the vertex
         * layout and the blending used unless the pack sets its own.
         */
        private Pass compileWorld(ShaderPack.Stage stage, PackTranslator.Mode mode, String defines,
                List<PackTranslator.Custom> customs, EntityDraws.Kind kind, String suffix) {
            try {
                var program = translateStage(stage, defines + volumeDefines(stage.name()), mode, customs,
                    stage.version());
                if (program.unsupportedSampler() != null) {
                    throw new IllegalStateException("it reads " + program.unsupportedSampler());
                }
                return compileTerrain(stage.name(), suffix, program, mode, kind == null ? null : GamePipelines.of(kind));
            } catch (RuntimeException exception) {
                job.propagateCancellation(exception);
                LoggerFactory.getLogger("Amethyst Renderer").error("Shader pack {} program {} failed: {}", name,
                    stage.name(), exception.getMessage());
                return null;
            }
        }

        /**
         * Draws recorded entity draws of one kind with a pack program into the pack's buffers. Fragments must be at
         * the depth the game drew, so only what is visible lands.
         */
        private void renderEntities(CommandEncoder encoder, Pass program,
                List<EntityDraws.Draw> draws, EntityDraws.Kind kind, GpuTextureView depth) {
            if (program == null || draws.stream().noneMatch(draw -> draw.kind() == kind)) {
                return;
            }
            var ids = draws == EntityDraws.HAND ? handIds : levelIds;
            if (ids == null) {
                return;
            }
            PassTimings.mark(program.name);
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + program.name);
            for (int target : program.targets) {
                attachWorld(descriptor, target);
            }
            descriptor.withDepthAttachment(depth, OptionalDouble.empty());
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                for (var compiled : program.all()) {
                    pass.setPipeline(compiled);
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    drawRecorded(pass, program, draws, ids, kind);
                }
            }
        }

        /** Draws the recorded draws of one kind in a pass whose pipeline is the program's. */
        private void drawRecorded(RenderPass pass, Pass program, List<EntityDraws.Draw> draws, GpuBuffer ids,
                EntityDraws.Kind kind) {
            try {
                for (int index = 0; index < draws.size(); index++) {
                    var draw = draws.get(index);
                    if (draw.kind() != kind || (long) index * 256 + 32 > ids.size()) {
                        continue;
                    }
                    boolean clouds = kind == EntityDraws.Kind.CLOUDS;
                    if (clouds ? EntityDraws.cloudInfo.isClosed() || EntityDraws.cloudFaces.isClosed()
                            || draw.indices().isClosed()
                            : draw.vertices().isClosed() || draw.indices().isClosed()) {
                        // The game reused the buffer for something else after drawing from it.
                        if (closedLogged.add(kind)) {
                            LoggerFactory.getLogger("Amethyst Renderer").warn(
                                "Some {} draws were gone before the pack could draw them", kind);
                        }
                        continue;
                    }
                    pass.setUniform("AmethystDraw", ids.slice((long) index * 256, 32));
                    // Clouds have no texture of their own in this version; packs multiply by a white one.
                    albedo = draw.texture() != null ? draw.texture() : whiteView;
                    albedoSampler = draw.sampler() != null ? draw.sampler()
                        : RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
                    pass.setUniform("Projection", draw.projection());
                    pass.setUniform("DynamicTransforms", draw.transforms());
                    bindSamplers(pass, program, null, null);
                    if (clouds) {
                        pass.setUniform("CloudInfo", EntityDraws.cloudInfo);
                        pass.setUniform("CloudFaces", EntityDraws.cloudFaces);
                    } else {
                        pass.setVertexBuffer(0, draw.vertices().slice());
                    }
                    pass.setIndexBuffer(draw.indices(), draw.indexType());
                    pass.drawIndexed(draw.indexCount(), 1, draw.firstIndex(), draw.baseVertex(), 0);
                }
            } finally {
                albedo = null;
                albedoSampler = null;
            }
        }

        /**
         * Attaches a buffer a world program draws into. A buffer the pack sized apart from the screen cannot share the
         * game's depth, so that output goes nowhere, as nothing could line up with it.
         */
        private void attachWorld(RenderPassDescriptor.Builder descriptor, int target) {
            if (sizes[target][0] == width && sizes[target][1] == height) {
                descriptor.withColorAttachment(views[target][read[target]], Optional.empty());
            } else {
                descriptor.withUnusedColorAttachment();
            }
        }

        /** Writes each recorded draw's numbers where its programs read them; returns the buffer, grown if needed. */
        private GpuBuffer writeIds(CommandEncoder encoder, List<EntityDraws.Draw> draws,
                GpuBuffer buffer) {
            if (draws.isEmpty()) {
                return buffer;
            }
            long size = (long) draws.size() * 256;
            if (buffer == null || buffer.size() < size) {
                if (buffer != null) {
                    buffer.close();
                }
                long capacity = Math.max(size * 2, 256 * 64);
                buffer = RenderSystem.getDevice().createBuffer(() -> "Amethyst draw ids",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, capacity);
            }
            var data = ByteBuffer.allocateDirect((int) size).order(ByteOrder.nativeOrder());
            for (int i = 0; i < draws.size(); i++) {
                var draw = draws.get(i);
                data.position(i * 256);
                data.putInt(draw.entityId()).putInt(draw.blockEntityId()).putInt(draw.itemId()).putInt(draw.stage())
                    .putInt(draw.shared() ? 1 : 0).putInt(0).putInt(0).putInt(0);
            }
            data.position(0);
            encoder.writeToBuffer(buffer.slice(0, size), data);
            return buffer;
        }

        /** Draws this frame's translucent terrain with the pack's water program, blended over its buffers. */
        private void renderWater(CommandEncoder encoder, GpuTextureView mainDepth) {
            PassTimings.mark("water");
            if (terrainTransform == null || terrainProjection == null) {
                return;
            }
            boolean distantWater = lodWater != null;
            // Distant water often writes other buffers than near water (Complementary's dh_water only colortex0), so
            // it gets its own pass then; it goes first either way, being farther than any near water.
            boolean shared = distantWater && Arrays.equals(lodWater.targets, water.targets);
            var inside = distantWater ? lodWaterInside : null;
            boolean insideShared = inside != null && Arrays.equals(inside.targets, water.targets);
            if (distantWater) {
                HorizonRenderer.prepareRedraw();
            }
            if (distantWater && !shared) {
                distantWaterPass(encoder, mainDepth, lodWater);
            }
            if (inside != null && !insideShared) {
                distantWaterPass(encoder, mainDepth, inside);
            }
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + water.name);
            for (int target : water.targets) {
                attachWorld(descriptor, target);
            }
            descriptor.withDepthAttachment(mainDepth, OptionalDouble.empty());
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                if (shared) {
                    drawDistantWater(pass, lodWater);
                }
                if (insideShared) {
                    drawDistantWater(pass, inside);
                }
                PassTimings.mark(pass, "near water");
                for (var compiled : water.all()) {
                    pass.setPipeline(compiled);
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform("Projection", terrainProjection);
                    pass.setUniform("TerrainUniform", terrainTransform);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, water, null, null);
                    TerrainBatches.redrawTranslucent(pass);
                }
            }
        }

        private void distantWaterPass(CommandEncoder encoder,
                GpuTextureView mainDepth, Pass program) {
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + program.name);
            for (int target : program.targets) {
                attachWorld(descriptor, target);
            }
            descriptor.withDepthAttachment(mainDepth, OptionalDouble.empty());
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                drawDistantWater(pass, program);
            }
        }

        private void drawFar(RenderPass pass, Pass program) {
            for (var compiled : program.all()) {
                pass.setPipeline(compiled);
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform(PackTranslator.BLOCK, frame);
                bindSamplers(pass, program, null, null);
                HorizonRenderer.redrawFar(pass);
            }
        }

        private void drawDistantWater(RenderPass pass, Pass program) {
            // The pack's dh programs get plain white albedo, as from Distant Horizons; its own water program the
            // distant block textures, like the terrain it stands in for.
            albedo = dhPrograms && program != lodWaterInside ? whiteView : LodModels.view();
            albedoSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            PassTimings.mark(pass, program == lodWaterInside ? "distant water inside" : "distant water");
            try {
                // Farther than any other water, so it goes first.
                if (program == lodWater && drawsFar()) drawFar(pass, lodWaterFar);
                for (var compiled : program.all()) {
                    pass.setPipeline(compiled);
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, program, null, null);
                    boolean drew = HorizonRenderer.redrawClear(pass);
                    if (program == lodWater && distantWaterLogged != drew) {
                        distantWaterLogged = drew;
                        LoggerFactory.getLogger("Amethyst Renderer").info("Shader pack {} draws distant water: {} ({}{})",
                            name, drew, lodWater.name(), lodWaterInside == null ? ""
                                : ", inside the render distance " + lodWaterInside.name());
                    }
                }
            } finally {
                albedo = null;
                albedoSampler = null;
            }
        }

        /** Translates and compiles one of the pack's shadow programs for one kind of geometry. */
        private Pass compileShadow(ShaderPack.Stage stage, String suffix, int renderStage, PackTranslator.Mode mode,
                String defines, List<PackTranslator.Custom> customs) {
            settings(stage.vertex());
            settings(stage.fragment());
            var program = translateStage(stage, defines + volumeDefines(stage.name()) + "#define AMETHYST_RENDER_STAGE "
                + renderStage + "\n", mode, customs, stage.version());
            if (program.unsupportedSampler() != null) {
                throw new IllegalStateException("it reads " + program.unsupportedSampler());
            }
            return compileTerrain(stage.name(), suffix, program, mode, null);
        }

        /**
         * The shadow pipeline for one kind of geometry: the solid terrain's own where the pack's program for it is
         * the same and does not ask which kind it draws, else its own; null if it fails.
         */
        private Pass shadowProgram(ShaderPack pack, String program, ShaderPack.Stage solid, String suffix,
                int renderStage, PackTranslator.Mode mode, String defines, List<PackTranslator.Custom> customs) {
            var stage = pack.shadowPrograms.getOrDefault(program, pack.shadow);
            if (stage == solid && mode == PackTranslator.Mode.SHADOW && !stage.vertex().contains("renderStage")
                    && !stage.fragment().contains("renderStage")
                    && (stage.geometry() == null || !stage.geometry().contains("renderStage"))) {
                return packShadow;
            }
            try {
                return compileShadow(stage, suffix, renderStage, mode, defines, customs);
            } catch (RuntimeException exception) {
                job.propagateCancellation(exception);
                LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} {} failed: {}", name, program,
                    exception.getMessage());
                return null;
            }
        }

        private Pass compileTerrain(String program, PackTranslator.Program translated, PackTranslator.Mode mode) {
            return compileTerrain(program, "", translated, mode, null);
        }

        private Pass compileTerrain(String program, String suffix, PackTranslator.Program translated,
                PackTranslator.Mode mode, RenderPipeline vanilla) {
            needsFocus |= translated.samplers().contains(PackTranslator.FOCUS_SAMPLER);
            boolean shadowPass = mode.shadow();
            var depthOnly = mode == PackTranslator.Mode.TERRAIN
                    || mode == PackTranslator.Mode.DH_TERRAIN && distantDepth(mode, translated) && !suffix.endsWith("_far")
                ? PackTranslator.depthOnly(translated, mode.distant()) : null;
            if (depthOnly != null) translated = PackTranslator.invariant(translated);
            var id = Identifier.fromNamespaceAndPath("amethyst_renderer",
                prefix + program + suffix);
            SOURCES.put(id, new String[] {translated.vertex(), translated.fragment()});
            PackGeometry.register(id.toString(), translated.geometry());
            var layout = BindGroupLayout.builder().withUniform(PackTranslator.BLOCK, UniformType.UNIFORM_BUFFER);
            for (var sampler : translated.samplers()) {
                GamePipelines.sampler(layout, sampler);
            }
            boolean entities = mode.drawTransforms();
            if (mode.entityVertices()) {
                layout.withUniform("AmethystDraw", UniformType.UNIFORM_BUFFER);
            }
            if (mode == PackTranslator.Mode.CLOUDS) {
                layout.withUniform("CloudInfo", UniformType.UNIFORM_BUFFER);
                layout.withUniform("CloudFaces", UniformType.TEXEL_BUFFER, GpuFormat.R8_SINT);
            }
            if (mode.distant()) {
                layout.withUniform("AmethystFaces", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT);
            }
            var terrainPipeline = vanilla != null ? vanilla
                : mode == PackTranslator.Mode.WEATHER ? GamePipelines.of(EntityDraws.Kind.WEATHER)
                : entities ? GamePipelines.of(EntityDraws.Kind.OPAQUE)
                : GamePipelines.terrain();
            // Only fragments at the depth the game already drew pass, so the terrain lands exactly where it is.
            var builder = RenderPipeline.builder()
                .withBindGroupLayout(BindGroupLayouts.GLOBALS)
                .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                .withBindGroupLayout(entities ? BindGroupLayouts.DYNAMIC_TRANSFORMS
                    : BindGroupLayouts.TERRAIN_INFO)
                .withBindGroupLayout(layout.build())
                .withLocation(id)
                .withVertexShader(id)
                .withFragmentShader(id)
                .withPrimitiveTopology(terrainPipeline.getPrimitiveTopology())
                .withDepthStencilState(shadowPass
                    ? new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true)
                    : mode == PackTranslator.Mode.ENTITY_TRANSLUCENT && suffix.equals("_coplanar_marking")
                    ? new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false, 1.0F, 2.0F)
                    : mode == PackTranslator.Mode.WATER || mode == PackTranslator.Mode.CLOUDS
                        || mode == PackTranslator.Mode.ENTITY_TRANSLUCENT
                    // Clouds write depth as the game's do, so a cloud's far faces do not show through its near ones.
                    // So do see-through entities, which the game leaves to the pack: players' skins use that render
                    // type, and packs find them in depthtex0 and depthtex1 as in Iris.
                    ? new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true)
                    : mode == PackTranslator.Mode.LOD_WATER || mode == PackTranslator.Mode.DH_WATER
                    // Distant water is not in the depth buffer; it only has to be in front of what is.
                    ? new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)
                    : mode == PackTranslator.Mode.TERRAIN || distantDepth(mode, translated)
                    // The game skips its own opaque terrain for the pack's (see drawsTerrain and drawsDistant).
                    ? new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true)
                    : mode.glint()
                    // As in the game: with a tolerance it also shone where the armor is see-through, on the wall behind.
                    ? new DepthStencilState(CompareOp.EQUAL, false)
                    : new DepthStencilState(
                        CompareOp.GREATER_THAN_OR_EQUAL, false, 1.0F, 2.0F))
                // Distant terrain culls as the game's distant pipelines do: its water has side faces at unit edges.
                // Water culls too, as the game's terrain does: its surface also has a face turned down, to be seen from
                // under water. Drawn from above as well, that face blended the surface twice, which nearly doubled
                // Eclipse's reflection alpha and made open water and shorelines brighter than in Iris.
                // Solid and cut-out terrain cull as well, as in the game and Iris. Flat plants are two faces back to
                // back: leaf litter a sheet facing up and down, sugar cane and glow berries crossed planes. Both
                // passed the equal-depth test, and the one facing away, lit from behind, drew over the other: leaf
                // litter turned black, and plants flickered as the frame's jitter picked a different face.
                .withCull((mode.distant() || mode == PackTranslator.Mode.WATER || mode == PackTranslator.Mode.TERRAIN)
                    && terrainPipeline.isCull());
            // Distant terrain has no vertex format: its programs read the faces themselves.
            var bindings = GamePipelines.vertexFormats(terrainPipeline);
            for (int i = 0; i < bindings.size(); i++) {
                builder.withVertexBinding(i, bindings.get(i));
            }
            int[] targets = translated.targets();
            if (shadowPass) {
                // The shadow program writes shadowcolor0 and shadowcolor1, by output index.
                targets = Arrays.stream(targets).filter(t -> t < 2).toArray();
                if (targets.length == 0) {
                    targets = new int[] {0};
                }
            }
            var standard = mode == PackTranslator.Mode.WATER || mode == PackTranslator.Mode.ENTITY_TRANSLUCENT
                    || mode == PackTranslator.Mode.WEATHER || mode == PackTranslator.Mode.LOD_WATER
                    || mode == PackTranslator.Mode.DH_WATER
                ? Optional.of(BlendFunction.TRANSLUCENT)
                : mode == PackTranslator.Mode.GLINT_SHARED ? Optional.of(BlendFunction.GLINT)
                : vanilla != null ? GamePipelines.blending(vanilla) : Optional.<BlendFunction>empty();
            var blends = new ArrayList<Optional<BlendFunction>>();
            var formats = new GpuFormat[targets.length];
            var masks = new int[targets.length];
            for (int i = 0; i < targets.length; i++) {
                formats[i] = shadowPass ? GpuFormat.RGBA8_UNORM : formatOf(targets[i]);
                masks[i] = shadowPass ? ColorTargetState.WRITE_ALL : maskOf(targets[i]);
                // The shadow map is drawn with one pipeline; its buffers share the first one's blend.
                blends.add(shadowPass ? blendFor(program, targets[0], standard) : blendFor(program, targets[i], standard));
                if (!shadowPass && targets[i] < used.length) {
                    used[targets[i]] = true;
                }
            }
            var group = WaterBlendPipeline.layeredBlend(mode, blends);
            boolean layered = group.isPresent() && !WaterBlendPipeline.usesStorage(translated);
            var otherBlends = setTargets(builder, blends, formats, masks);
            if (layered && !independentBlend && !blends.getFirst().equals(group)) {
                // In the replay fallback, accumulate color over every visible layer before writing the
                // nearest fragment's unblended refraction/material data.
                setGroup(builder, blends, formats, masks, group);
                otherBlends = List.of(Optional.empty());
            }
            var pipeline = builder.build();
            if (layered && independentBlend) {
                pipeline = new WaterBlendPipeline(pipeline, blends, formats, masks);
                otherBlends = List.of();
                LoggerFactory.getLogger("Amethyst Renderer").info(
                    "Shader pack program {} uses independent water blending in one draw", program);
            }
            var compiled = job.compile(pipeline, GpuFormat.D32_FLOAT, formats);
            if (compiled == null) {
                LoggerFactory.getLogger("Amethyst Renderer").error("Translated {} vertex shader:\n{}", program,
                    translated.vertex());
                LoggerFactory.getLogger("Amethyst Renderer").error("Translated {} fragment shader:\n{}", program,
                    translated.fragment());
                throw new IllegalStateException(program + " did not compile, see the log");
            }
            for (var sampler : translated.samplers()) {
                wantsShadow |= SHADOW_DEPTH.contains(sampler) || SHADOW_COLOR.contains(sampler);
            }
            CompiledRenderPipeline afterDepth = null;
            if (depthOnly != null) {
                // Writing no depth is what lets the card skip hidden pixels before it shades them: with a discard in the
                // program, it otherwise waits for the program to know what to write.
                var usual = pipeline.getDepthStencilState();
                builder.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false));
                afterDepth = job.compile(builder.build(), GpuFormat.D32_FLOAT, formats);
                builder.withDepthStencilState(Optional.of(usual));
            }
            var extra = extraPipelines(program, builder, blends, GpuFormat.D32_FLOAT, formats, masks, otherBlends);
            var depth = afterDepth == null ? null : compileDepthOnly(program + suffix, depthOnly, mode, builder, formats);
            return new Pass(program + suffix, pipeline, compiled, targets, translated.samplers(), translated.samplerTypes(),
                extra, depth == null ? null : new DepthFirst(depth, afterDepth));
        }

        /** The pipeline that draws only a program's depth, in the same render pass; null if it does not compile. */
        private CompiledRenderPipeline compileDepthOnly(String program, PackTranslator.Program translated,
                PackTranslator.Mode mode, RenderPipeline.Builder builder, GpuFormat[] formats) {
            if (mode.distant() && PackTranslator.keepsPlaces(translated.vertex())) {
                // Without the pack's own work on each corner. The samplers stay those the pipeline is laid out for.
                var plain = PackTranslator.depthOnly(PackTranslator.translate("void main() { gl_Position = ftransform(); }\n",
                    "void main() { }\n", defines(), PackTranslator.Mode.DH_TERRAIN, List.of(), 120), true);
                translated = new PackTranslator.Program(plain.vertex(), plain.fragment(), translated.samplers(),
                    translated.targets(), translated.samplerTypes());
            }
            var id = Identifier.fromNamespaceAndPath("amethyst_renderer", prefix + program + "_depth");
            SOURCES.put(id, new String[] {translated.vertex(), translated.fragment()});
            builder.withLocation(id).withVertexShader(id).withFragmentShader(id)
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true));
            for (int i = 0; i < formats.length; i++) {
                builder.withColorTargetState(i, GamePipelines.target(Optional.empty(), formats[i],
                    ColorTargetState.WRITE_NONE));
            }
            return job.compile(builder.build(), GpuFormat.D32_FLOAT, formats);
        }

        /** Whether a program for solid distant terrain writes the depth itself, as {@link #drawsDistant} needs. */
        private boolean distantDepth(PackTranslator.Mode mode, PackTranslator.Program program) {
            return (mode == PackTranslator.Mode.DH_TERRAIN || mode == PackTranslator.Mode.LOD)
                && terrain != null && worldDepthCopy != null && program.geometry() == null;
        }

        /** Draws the sky program behind everything the game drew, into the pack's color buffers. */
        private void renderSky(CommandEncoder encoder, GpuTextureView mainDepth) {
            PassTimings.mark("sky");
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + sky.name);
            for (int target : sky.targets) {
                attachWorld(descriptor, target);
            }
            descriptor.withDepthAttachment(mainDepth, OptionalDouble.empty());
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                for (var compiled : sky.all()) {
                    pass.setPipeline(compiled);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, sky, null, null);
                    pass.draw(3, 1, 0, 0);
                }
            }
        }

        /** Writes the depth packs read for distant terrain, where the game drew it; see DISTANT_DEPTH_SHADER. */
        private void renderDistantDepth(CommandEncoder encoder,
                GpuTextureView mainDepth, boolean translucent) {
            PassTimings.mark(translucent ? "distant water depth" : "distant depth");
            if (distantDepthParams == null) {
                distantDepthOpaque = opaqueDistantDepthPipeline();
                distantDepthClear = distantDepthPipeline(false);
                distantDepthFar = distantDepthPipeline(true);
                distantDepthParams = RenderSystem.getDevice().createBuffer(() -> "Amethyst distant depth",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 144);
            }
            var pipeline = translucent ? distantDepthClear : distantDepthOpaque;
            if (pipeline == null) return;
            if (!translucent) {
                var data = distantDepthData.clear();
                var projection = dhPrograms ? uniforms.dhProjection : uniforms.gbufferProjection;
                projection.get(0, data);
                data.putFloat(64, dhPrograms ? 1.0F : 0.0F);
                var fromClip = new Matrix4d(HorizonRenderer.levelProjection())
                    .m02(0.0).m12(0.0).m22(0.0).m32(1.0).invert();
                new Matrix4f(new Matrix4d(projection).mul(fromClip)).get(80, data);
                encoder.writeToBuffer(distantDepthParams.slice(), data);
                if (!HorizonRenderer.drawing()) return;
                var all = RenderPassDescriptor.builder(() -> "Amethyst distant depth")
                    .withColorAttachment(depthView, Optional.empty()).withColorAttachment(depth1View, Optional.empty())
                    .withColorAttachment(dhDepth0View, Optional.empty()).withColorAttachment(dhDepth1View, Optional.empty());
                try (var pass = encoder.createRenderPass(all.build())) {
                    pass.setPipeline(pipeline);
                    pass.setUniform("AmethystDistantDepth", distantDepthParams.slice());
                    GamePipelines.texture(pass, "MainDepth", mainDepth, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                    pass.draw(3, 1, 0, 0);
                }
                return;
            }
            HorizonRenderer.prepareRedraw();
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst distant depth");
            descriptor.withColorAttachment(depthView, Optional.empty())
                .withColorAttachment(depth1View, Optional.empty())
                .withColorAttachment(dhDepth0View, Optional.empty())
                .withColorAttachment(dhDepth1View, Optional.empty());
            descriptor.withDepthAttachment(mainDepth, OptionalDouble.empty());
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                pass.setPipeline(pipeline);
                pass.setUniform("AmethystDistantDepth", distantDepthParams.slice());
                HorizonRenderer.redrawClear(pass);
                if (drawsFar() && distantDepthFar != null) {
                    pass.setPipeline(distantDepthFar);
                    pass.setUniform("AmethystDistantDepth", distantDepthParams.slice());
                    HorizonRenderer.redrawFar(pass);
                }
            }
        }

        /** depthtex0, depthtex1, dhDepthTex0 and dhDepthTex1, which distant terrain writes its depth to. */
        private static final GpuFormat[] DISTANT_DEPTHS = {GpuFormat.R32_FLOAT, GpuFormat.R32_FLOAT,
            GpuFormat.R32_FLOAT, GpuFormat.R32_FLOAT};

        private static CompiledRenderPipeline opaqueDistantDepthPipeline() {
            var builder = RenderPipeline.builder()
                .withBindGroupLayout(GamePipelines.sampler(BindGroupLayout.builder()
                    .withUniform("AmethystDistantDepth", UniformType.UNIFORM_BUFFER), "MainDepth").build())
                .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer", "pipeline/pack_distant_depth"))
                .withVertexShader(OPAQUE_DISTANT_DEPTH_SHADER)
                .withFragmentShader(OPAQUE_DISTANT_DEPTH_SHADER)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withCull(false);
            for (int i = 0; i < 4; i++) {
                builder.withColorTargetState(i, GamePipelines.target(Optional.empty(), GpuFormat.R32_FLOAT,
                    ColorTargetState.WRITE_ALL));
            }
            return GamePipelines.compiled(builder.build(), null, DISTANT_DEPTHS);
        }

        private CompiledRenderPipeline distantDepthPipeline(boolean far) {
            var builder = RenderPipeline.builder()
                .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                .withBindGroupLayout(BindGroupLayout.builder()
                    .withUniform("AmethystDistantDepth", UniformType.UNIFORM_BUFFER).build())
                .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer",
                    far ? "pipeline/pack_distant_depth_far" : "pipeline/pack_distant_depth_clear"))
                .withVertexShader(DISTANT_DEPTH_SHADER)
                .withFragmentShader(DISTANT_DEPTH_SHADER)
                .withBindGroupLayout(HorizonPipeline.PACK_FACES)
                .withPrimitiveTopology(PrimitiveTopology.QUADS)
                .withDepthStencilState(
                    new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                .withCull(HorizonPipeline.VOXEL_CLEAR_PIPELINE.isCull())
                .withShaderDefine("AMETHYST_DISTANT_CLEAR");
            if (far) builder.withShaderDefine("AMETHYST_FAR");
            for (int i = 0; i < 4; i++) {
                // Clear faces only add to the depth that includes translucents: dhDepthTex0, or depthtex0.
                boolean write = dhPrograms ? i == 2 : i == 0;
                builder.withColorTargetState(i, GamePipelines.target(Optional.empty(), GpuFormat.R32_FLOAT,
                    write ? ColorTargetState.WRITE_ALL : 0));
            }
            return GamePipelines.compiled(builder.build(), GpuFormat.D32_FLOAT, DISTANT_DEPTHS);
        }

        /** Draws Amethyst's distant terrain with the pack's terrain program, where the game drew it. */
        private void renderDistant(CommandEncoder encoder, GpuTextureView mainDepth) {
            PassTimings.mark("distant terrain");
            HorizonRenderer.prepareRedraw();
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + lod.name);
            for (int target : lod.targets) {
                attachWorld(descriptor, target);
            }
            descriptor.withDepthAttachment(mainDepth, OptionalDouble.empty());
            boolean depthFirst = lod.depthFirst != null && distantWay.beginSecond();
            if (depthFirst) {
                try (var pass = encoder.createRenderPass(descriptor.build())) {
                    pass.setPipeline(lod.depthFirst.depth);
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, lod, null, null);
                    HorizonRenderer.redrawOpaque(pass);
                }
                PassTimings.mark("distant terrain color");
            }
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                // DH meshes supply surface color per vertex. A legacy texture multiply must be neutral.
                // Sampling the LOD atlas at screen coordinates paints unrelated sprites across the horizon.
                albedo = dhPrograms ? whiteView : LodModels.view();
                albedoSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
                boolean drew = false;
                for (var compiled : lod.all()) {
                    pass.setPipeline(depthFirst && compiled == lod.compiled ? lod.depthFirst.color : compiled);
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, lod, null, null);
                    drew = HorizonRenderer.redrawOpaque(pass);
                }
                if (drawsFar()) {
                    // Its colors are whole, also for packs that multiply them with a texture.
                    albedo = whiteView;
                    drawFar(pass, lodFar);
                }
                if (distantLogged != drew) {
                    distantLogged = drew;
                    LoggerFactory.getLogger("Amethyst Renderer").info("Shader pack {} draws distant terrain: {} ({})",
                        name, drew, lod.name());
                }
            } finally {
                albedo = null;
                albedoSampler = null;
            }
            if (lod.depthFirst != null) distantWay.end();
        }

        /** Draws the solid and cut-out terrain with the pack's terrain program into its color buffers. */
        private void renderTerrain(CommandEncoder encoder, GpuTextureView mainDepth) {
            PassTimings.mark("terrain");
            if (terrainTransform == null || terrainProjection == null) {
                return;
            }
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + terrain.name);
            for (int target : terrain.targets) {
                attachWorld(descriptor, target);
            }
            descriptor.withDepthAttachment(mainDepth, OptionalDouble.empty());
            boolean depthFirst = terrain.depthFirst != null && nearWay.beginSecond();
            try (var pass = encoder.createRenderPass(descriptor.build())) {
                var programs = new ArrayList<CompiledRenderPipeline>(terrain.all);
                if (depthFirst) {
                    programs.set(0, terrain.depthFirst.color);
                    programs.addFirst(terrain.depthFirst.depth);
                }
                for (var compiled : programs) {
                    if (depthFirst && compiled == terrain.depthFirst.color) PassTimings.mark(pass, "terrain color");
                    pass.setPipeline(compiled);
                    RenderSystem.bindDefaultUniforms(pass);
                    pass.setUniform("Projection", terrainProjection);
                    pass.setUniform("TerrainUniform", terrainTransform);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, terrain, null, null);
                    TerrainBatches.redrawOpaque(pass);
                }
            }
            if (terrain.depthFirst != null) nearWay.end();
        }

        /** Set when the buffers are new, so the next frame clears even the ones the pack keeps. */
        boolean fresh;

        private void resize(int width, int height) {
            closeTargets();
            fresh = true;
            this.width = width;
            this.height = height;
            var device = RenderSystem.getDevice();
            int usage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST
                | GpuTexture.USAGE_COPY_SRC;
            for (int i = 0; i < colors.length; i++) {
                var declared = i == 0 ? null : bufferSizes.get(i);
                sizes[i][0] = declared == null ? width : Math.max(1, declared[2] != 0.0F
                    ? Math.round(width * declared[0]) : (int) declared[0]);
                sizes[i][1] = declared == null ? height : Math.max(1, declared[2] != 0.0F
                    ? Math.round(height * declared[1]) : (int) declared[1]);
                if (!used[i] && i != 0) {
                    continue;
                }
                int levels = mipmapped[i] ? 32 - Integer.numberOfLeadingZeros(Math.max(sizes[i][0], sizes[i][1])) : 1;
                storageMade[i] = storage != null && storageColors[i] && PackStorage.storageCapable(formatOf(i));
                if (storage != null && storageColors[i] && !storageMade[i]) {
                    LoggerFactory.getLogger("Amethyst Renderer").warn("colorimg{} of {}: this GPU cannot write {} images",
                        i, name, formatOf(i));
                }
                int bufferUsage = usage | (storageMade[i] ? PackStorage.STORAGE_USAGE : 0);
                for (int j = 0; j < 2; j++) {
                    int index = i;
                    colors[i][j] = device.createTexture(() -> "Amethyst colortex" + index, bufferUsage, formatOf(i),
                        sizes[i][0], sizes[i][1], 1, levels);
                    views[i][j] = device.createTextureView(colors[i][j], 0, 1);
                    if (levels > 1) {
                        mipViews[i][j] = device.createTextureView(colors[i][j]);
                        levelViews[i][j] = new GpuTextureView[levels];
                        for (int level = 0; level < levels; level++) {
                            levelViews[i][j][level] = device.createTextureView(colors[i][j], level, 1);
                        }
                    }
                }
            }
            if (focusPass != null) {
                for (int i = 0; i < focusTextures.length; i++) {
                    focusTextures[i] = device.createTexture(() -> "Amethyst focus history", usage, GpuFormat.R32_FLOAT, 1, 1, 1, 1);
                    focusViews[i] = device.createTextureView(focusTextures[i]);
                }
            }
            if (smoothPass != null) {
                for (int i = 0; i < smoothTextures.length; i++) {
                    // One texel stands for no history yet.
                    smoothTextures[i] = device.createTexture(() -> "Amethyst smooth values", usage, GpuFormat.R32_FLOAT,
                        Math.max(2, smoothCount), 1, 1, 1);
                    smoothViews[i] = device.createTextureView(smoothTextures[i]);
                }
            }
            depth = device.createTexture(() -> "Amethyst pack depth", usage, GpuFormat.R32_FLOAT, width, height, 1, 1);
            depthView = device.createTextureView(depth);
            depth1 = device.createTexture(() -> "Amethyst pack depth without translucents", usage, GpuFormat.R32_FLOAT,
                width, height, 1, 1);
            depth1View = device.createTextureView(depth1);
            dhDepth0 = device.createTexture(() -> "Amethyst dhDepthTex0", usage, GpuFormat.R32_FLOAT, width, height, 1, 1);
            dhDepth0View = device.createTextureView(dhDepth0);
            dhDepth1 = device.createTexture(() -> "Amethyst dhDepthTex1", usage, GpuFormat.R32_FLOAT, width, height, 1, 1);
            dhDepth1View = device.createTextureView(dhDepth1);
            if (waterFloor != null) {
                floorDepth = device.createTexture(() -> "Amethyst water floor depth", usage, GpuFormat.R32_FLOAT, width, height, 1, 1);
                floorDepthView = device.createTextureView(floorDepth);
            }
            if (storage != null) {
                storage.resize(width, height);
            }
            if (frame == null) {
                if (textures == null || textures.get(noiseSpec) == null) {
                    noise = device.createTexture(() -> "Amethyst noise", GpuTexture.USAGE_TEXTURE_BINDING
                        | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, noiseSize, noiseSize, 1, 1);
                    noiseView = device.createTextureView(noise);
                    // Iris uses a repeatable, opaque RGB field in column-major order.
                    var random = new Random(0);
                    try (var image = new NativeImage(noiseSize, noiseSize, false)) {
                        for (int x = 0; x < noiseSize; x++) {
                            for (int y = 0; y < noiseSize; y++) {
                                image.setPixel(x, y, 0xff000000 | random.nextInt());
                            }
                        }
                        GameTextures.write(noise, image);
                    }
                }
                white = device.createTexture(() -> "Amethyst white", GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
                whiteView = device.createTextureView(white);
                try (var image = new NativeImage(1, 1, false)) {
                    image.setPixel(0, 0, 0xffffffff);
                    GameTextures.write(white, image);
                }
                flatNormal = device.createTexture(() -> "Amethyst flat normal", GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
                flatNormalView = device.createTextureView(flatNormal);
                black = device.createTexture(() -> "Amethyst black", GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
                blackView = device.createTextureView(black);
                try (var image = new NativeImage(1, 1, false)) {
                    // setPixel takes ARGB: a flat normal (0.5, 0.5, 1) pointing out of the surface, full height.
                    image.setPixel(0, 0, 0xff8080ff);
                    GameTextures.write(flatNormal, image);
                    image.setPixel(0, 0, 0x00000000);
                    GameTextures.write(black, image);
                }
                frame = device.createBuffer(() -> "Amethyst pack uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                    PackUniforms.SIZE);
                frameData = ByteBuffer.allocateDirect(PackUniforms.SIZE).order(ByteOrder.nativeOrder());
            }
        }

        void render(CameraRenderState camera, Matrix4fc levelProjection,
                PlayerRenderState player,
                EntityRenderDispatcher dispatcher) {
            var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            if (main.width != width || main.height != height) {
                resize(main.width, main.height);
            }
            var device = RenderSystem.getDevice();
            var encoder = device.createCommandEncoder();
            frameData.clear();
            PassTimings.begin();
            PassTimings.mark("clear");
            uniforms.write(frameData, camera, levelProjection, width, height);
            frameData.flip();
            encoder.writeToBuffer(frame.slice(), frameData);
            for (int i = 1; i < colors.length; i++) {
                if (colors[i][0] != null && (!keep[i] || fresh)) {
                    // Like OptiFine and Iris: colortex1 starts white, the others black and clear.
                    // A pack may set its own color with const vec4 colortexNClearColor.
                    var color = clearColors[i] != null ? new Vector4f(clearColors[i])
                        : i == 1 ? new Vector4f(1.0F) : new Vector4f(0.0F, 0.0F, 0.0F, 0.0F);
                    if (alphaless[i]) {
                        color.w = 1.0F;
                    }
                    encoder.clearColorTexture(colors[i][read[i]], color);
                    if (fresh) {
                        encoder.clearColorTexture(colors[i][1 - read[i]], color);
                    }
                }
            }
            fresh = false;
            if (smoothPass != null) {
                run(encoder, smoothPass, null, null, smoothViews[1 - smoothIndex]);
                smoothIndex = 1 - smoothIndex;
                smoothValid = true;
            }
            if (storage != null) {
                // Iris's order: images cleared, setup once, begin, the shadow map, shadowcomp, prepare.
                storage.activate();
                storage.beginFrame();
                if (!setupDone) {
                    setupPasses.forEach(pass -> runComputes(pass, false));
                    setupDone = true;
                }
                beginPasses.forEach(pass -> runComputes(pass, false));
            }
            EntityDraws.BODY.clear();
            if (shadowPipeline != null && packShadowEntities != null) {
                bodyIds = writeIds(encoder, playerShadow.build(camera, player, dispatcher, !entityShadows), bodyIds);
            }
            levelIds = writeIds(encoder, EntityDraws.LEVEL, levelIds);
            if (shadowPipeline != null) renderShadow(encoder);
            shadowcompPasses.forEach(pass -> runComputes(pass, true));
            run(encoder, prepare, main.getColorTextureView(), main.getDepthTextureView(), null);
            for (var pass : packPrepare) {
                run(encoder, pass, null, null, null);
            }
            encoder.clearColorTexture(dhDepth0, new Vector4f(1.0F));
            encoder.clearColorTexture(dhDepth1, new Vector4f(1.0F));
            boolean distantDepth = distant && lod != null;
            boolean ownTerrain = drawsTerrain() && worldDepthCopy != null;
            if (distantDepth && !ownTerrain) {
                renderDistantDepth(encoder, main.getDepthTextureView(), false);
            }
            if (sky != null) {
                renderSky(encoder, main.getDepthTextureView());
            }
            renderEntities(encoder, drawPasses.get(EntityDraws.Kind.CELESTIAL), EntityDraws.LEVEL,
                EntityDraws.Kind.CELESTIAL, main.getDepthTextureView());
            if (terrain != null) {
                renderTerrain(encoder, main.getDepthTextureView());
            }
            if (lod != null) {
                renderDistant(encoder, main.getDepthTextureView());
            }
            var worldDepth = main.getDepthTextureView();
            renderEntities(encoder, entities, EntityDraws.LEVEL, EntityDraws.Kind.OPAQUE, worldDepth);
            renderEntities(encoder, drawPasses.getOrDefault(EntityDraws.Kind.BLOCK, entities), EntityDraws.LEVEL,
                EntityDraws.Kind.BLOCK, worldDepth);
            // As in Iris, entities with see-through render types (players' skins among them) are drawn with
            // the other entities, before the deferred programs and the opaque depth copy. Drawn after them,
            // the player was missing from depthtex0 and depthtex1, so fog and light shafts went through it.
            // Packs whose see-through entities light themselves get them later, with the translucents.
            if (!separateEntityDraws()) {
                renderEntities(encoder, entitiesTranslucent, EntityDraws.LEVEL, EntityDraws.Kind.TRANSLUCENT,
                    worldDepth);
                renderEntities(encoder, drawPasses.get(EntityDraws.Kind.COPLANAR_MARKING), EntityDraws.LEVEL,
                    EntityDraws.Kind.COPLANAR_MARKING, worldDepth);
            }
            for (var kind : new EntityDraws.Kind[] {EntityDraws.Kind.BEACON, EntityDraws.Kind.EYES,
                    EntityDraws.Kind.GLINT, EntityDraws.Kind.GLINT_SHARED, EntityDraws.Kind.PARTICLE, EntityDraws.Kind.DAMAGED,
                    EntityDraws.Kind.LINES}) {
                if (kind == EntityDraws.Kind.PARTICLE && EntityDraws.lateParticles) continue;
                renderEntities(encoder, drawPasses.get(kind), EntityDraws.LEVEL, kind, worldDepth);
            }
            if (ownTerrain) {
                // The game drew no terrain, so the depth the prepare pass copied has none: copy it again now the
                // pack drew it, then mark distant terrain where the near world leaves it showing.
                run(encoder, worldDepthCopy, main.getColorTextureView(), main.getDepthTextureView(), depthView);
                if (distantDepth) {
                    renderDistantDepth(encoder, main.getDepthTextureView(), false);
                }
            }
            // Iris samples native reverse Z at beginHand, before the held item and translucents.
            // Two different 1x1 attachments avoid read/write feedback and GPU-to-CPU synchronization.
            if (focusPass != null && main.getDepthTextureView() != null) {
                int next = 1 - focusIndex;
                run(encoder, focusPass, null, main.getDepthTextureView(), focusViews[next]);
                focusIndex = next;
                focusValid = true;
            }
            // Iris order: opaque world, the solid hand, the deferred programs, water and see-through things, the
            // see-through hand, then the composite programs. The game draws the hand after the world, so the rest
            // of the frame waits for it.
            PassTimings.mark("game, hand");
            pending = true;
            pendingPass = 0;
            worldDepthSaved = false;
        }

        /** Keeps the world's depth before the game clears it to draw the hand. */
        void saveWorldDepth() {
            var source = Minecraft.getInstance().gameRenderer.mainRenderTarget().getDepthTexture();
            if (source == null) {
                return;
            }
            int width = source.getWidth(0);
            int height = source.getHeight(0);
            if (worldDepth == null || worldDepth.getWidth(0) != width || worldDepth.getHeight(0) != height
                    || worldDepth.getFormat() != source.getFormat()) {
                closeWorldDepth();
                var device = RenderSystem.getDevice();
                worldDepth = device.createTexture(() -> "Amethyst world depth", GpuTexture.USAGE_RENDER_ATTACHMENT
                    | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, source.getFormat(), width, height, 1, 1);
                worldDepthView = RenderSystem.getDevice().createTextureView(worldDepth);
            }
            RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(source, worldDepth, 0, 0, 0, 0, 0,
                width, height);
            worldDepthSaved = true;
        }

        private void closeWorldDepth() {
            if (worldDepth != null) {
                closeTexture(worldDepth, worldDepthView);
                worldDepth = null;
                worldDepthView = null;
            }
            worldDepthSaved = false;
        }

        /**
         * Writes the hand's depth into the pack's depthtex0, as Iris's depth buffer holds it, and with {@code solid}
         * into depthtex1 too: Iris copies that before see-through things, after the solid hand.
         */
        private void writeHandDepth(CommandEncoder encoder, GpuTextureView handZ,
                boolean solid) {
            for (var target : solid ? List.of(depthView, depth1View) : List.of(depthView)) {
                var descriptor = RenderPassDescriptor.builder(() -> "Amethyst hand depth")
                    .withColorAttachment(target, Optional.empty());
                try (var pass = encoder.createRenderPass(descriptor.build())) {
                    pass.setPipeline(handDepth.compiled);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, handDepth, null, handZ);
                    pass.draw(PackTranslator.FULLSCREEN_VERTICES, 1, 0, 0);
                }
            }
        }

        /** The rest of the frame, once the game has drawn the hand: the hand program, composites and final. */
        void finish(boolean handDrawn) {
            if (!pending) {
                return;
            }
            pending = false;
            var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            // The game cleared its depth for the hand: the world's depth is the copy kept just before.
            var handZ = main.getDepthTextureView();
            var worldZ = worldDepthSaved ? worldDepthView : handZ;
            boolean drawHand = handDrawn && hand != null && !EntityDraws.HAND.isEmpty()
                && worldDepthSaved;
            if (drawHand) {
                handIds = writeIds(encoder, EntityDraws.HAND, handIds);
                renderEntities(encoder, hand, EntityDraws.HAND, EntityDraws.Kind.OPAQUE, handZ);
                renderEntities(encoder, drawPasses.get(EntityDraws.Kind.GLINT), EntityDraws.HAND, EntityDraws.Kind.GLINT,
                    handZ);
                renderEntities(encoder, drawPasses.get(EntityDraws.Kind.GLINT_SHARED), EntityDraws.HAND,
                    EntityDraws.Kind.GLINT_SHARED, handZ);
                var descriptor = RenderPassDescriptor.builder(() -> "Amethyst hand in world depth")
                    .withColorAttachment(main.getColorTextureView(), Optional.empty())
                    .withDepthAttachment(worldZ, OptionalDouble.empty());
                try (var pass = encoder.createRenderPass(descriptor.build())) {
                    pass.setPipeline(handOcclude.compiled);
                    pass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(pass, handOcclude, null, handZ);
                    pass.draw(PackTranslator.FULLSCREEN_VERTICES, 1, 0, 0);
                }
                writeHandDepth(encoder, handZ, true);
            }
            int index = pendingPass;
            while (index < passes.size() && passes.get(index).name.startsWith("deferred")) {
                run(encoder, passes.get(index++), null, null, null);
            }
            drawWater(encoder, main, worldZ);
            if (drawHand) {
                renderEntities(encoder, handTranslucent != null ? handTranslucent : hand, EntityDraws.HAND,
                    EntityDraws.Kind.TRANSLUCENT, handZ);
                // The water's depth replaced the hand's in depthtex0.
                writeHandDepth(encoder, handZ, false);
            }
            worldDepthSaved = false;
            for (; index < passes.size(); index++) {
                run(encoder, passes.get(index), null, null, null);
            }
            run(encoder, finalPass != null ? finalPass : copy, null, null, main.getColorTextureView());
            // Over the finished image, in the world's depth with the hand in it: what the pack has no program for.
            PassTimings.mark("overlays");
            drawOverlays(encoder, main.getColorTextureView(), worldZ, EntityDraws.OVERLAYS);
            drawOverlays(encoder, main.getColorTextureView(), handZ, EntityDraws.HAND_OVERLAYS);
            PassTimings.end();
        }

        /**
         * See-through entities go with the translucents, after the deferred programs, when the pack lights them in its
         * own gbuffers_entities_translucent (Sildur's, Reimagined) or asks for that with separateEntityDraws (Bliss,
         * Eclipse, Hysteria, Photon), as they look in Iris. Before deferred, the deferred programs lit them again with
         * the lighting data of whatever was behind them, so they came out black or brown. Packs that only have
         * gbuffers_entities write material data for the deferred programs, so theirs stay before deferred.
         */
        private boolean separateEntityDraws() {
            return entitiesAfterDeferred;
        }

        /** Vanilla's classic transparency (and Iris) draws translucent entity models before translucent terrain.
         * Otherwise water already in the depth buffer rejects the submerged part of a dropped glass/ice item. */
        private void drawTranslucentModels(CommandEncoder encoder, GpuTextureView depth) {
            if (separateEntityDraws()) {
                renderEntities(encoder, entitiesTranslucent, EntityDraws.LEVEL, EntityDraws.Kind.TRANSLUCENT, depth);
                renderEntities(encoder, drawPasses.get(EntityDraws.Kind.COPLANAR_MARKING), EntityDraws.LEVEL,
                    EntityDraws.Kind.COPLANAR_MARKING, depth);
            }
        }

        /** Late effects retain their existing particle, cloud, weather order. */
        private void drawTranslucents(CommandEncoder encoder, GpuTextureView depth) {
            renderEntities(encoder, drawPasses.get(EntityDraws.Kind.BEACON_TRANSLUCENT), EntityDraws.LEVEL,
                EntityDraws.Kind.BEACON_TRANSLUCENT, depth);
            if (EntityDraws.lateParticles) {
                renderEntities(encoder, drawPasses.get(EntityDraws.Kind.PARTICLE), EntityDraws.LEVEL,
                    EntityDraws.Kind.PARTICLE, depth);
            }
            renderEntities(encoder, drawPasses.get(EntityDraws.Kind.PARTICLE_TRANSLUCENT), EntityDraws.LEVEL,
                EntityDraws.Kind.PARTICLE_TRANSLUCENT, depth);
            // Iris's order: clouds come after particles and before rain and snow.
            renderEntities(encoder, drawPasses.get(EntityDraws.Kind.CLOUDS), EntityDraws.LEVEL,
                EntityDraws.Kind.CLOUDS, depth);
            renderEntities(encoder, weather, EntityDraws.LEVEL, EntityDraws.Kind.WEATHER, depth);
        }

        /** Draws the pack's water, if it has a water program. */
        private void drawWater(CommandEncoder encoder,
                RenderTarget main, GpuTextureView worldZ) {
            drawTranslucentModels(encoder, worldZ);
            if (water == null) {
                drawTranslucents(encoder, worldZ);
                return;
            }
            if (waterFloor != null && dhPrograms) run(encoder, waterFloor, null, null, floorDepthView);
            renderWater(encoder, worldZ);
            drawTranslucents(encoder, worldZ);
            run(encoder, redepth, main.getColorTextureView(), worldZ, depthView);
            // Deferred lighting consumes opaque depth. The water surface belongs to the later composite
            // passes, where the difference between depth 0 and 1 measures the thickness of the water.
            if (lodWater != null && lod != null && distant) {
                renderDistantDepth(encoder, worldZ, true);
            }
        }

        private void run(CommandEncoder encoder, Pass pass, GpuTextureView mainColor,
                GpuTextureView mainDepth, GpuTextureView output) {
            // As in Iris, a pass's compute programs run before its fragment program.
            runComputes(pass.name, false);
            if (pass.compiled == null) {
                return;
            }
            var mips = mipmapsFor.get(pass.name);
            if (mips != null) {
                // As in Iris, the levels are made from what the program reads, just before it runs.
                mips.stream().forEach(index -> downsample(encoder, index, read[index]));
            }
            PassTimings.mark(pass.name);
            var descriptor = RenderPassDescriptor.builder(() -> "Amethyst " + pass.name);
            boolean prepare = pass == this.prepare;
            if (output != null) {
                if (pass == redepth) descriptor.withColorAttachment(output, Optional.empty());
                else descriptor.withColorAttachment(output);
                if (pass == worldDepthCopy) descriptor.withColorAttachment(depth1View);
            } else {
                // Every output of one program must be the same size; the first one sets it, as in Iris.
                int[] size = sizes[pass.targets[0]];
                for (int i = 0; i < pass.targets.length; i++) {
                    if (prepare && i == 1) {
                        descriptor.withColorAttachment(depthView);
                    } else if (prepare && i == 2) {
                        descriptor.withColorAttachment(depth1View);
                    } else {
                        int target = pass.targets[i];
                        if (sizes[target][0] == size[0] && sizes[target][1] == size[1]) {
                            descriptor.withColorAttachment(views[target][1 - read[target]]);
                        } else {
                            descriptor.withUnusedColorAttachment();
                        }
                    }
                }
            }
            try (var renderPass = encoder.createRenderPass(descriptor.build())) {
                for (var compiled : pass.all()) {
                    renderPass.setPipeline(compiled);
                    renderPass.setUniform(PackTranslator.BLOCK, frame);
                    bindSamplers(renderPass, pass, mainColor, mainDepth);
                    renderPass.draw(PackTranslator.FULLSCREEN_VERTICES, 1, 0, 0);
                }
            }
            if (output == null) {
                Integer mask = flipMasks.get(pass);
                if (mask == null) {
                    mask = PackPassPlan.flipMask(pass.targets, sizes, prepare, pass.name, flips, i -> views[i][0] != null);
                    flipMasks.put(pass, mask);
                }
                PackPassPlan.flip(mask, read);
            }
        }

        /** Fills every mip level of one copy of a color buffer from its first. */
        private void downsample(CommandEncoder encoder, int index, int copy) {
            PassTimings.mark("mipmaps " + index);
            var levels = levelViews[index][copy];
            if (levels == null) {
                return;
            }
            var format = formatOf(index);
            var pipeline = downsamplers.computeIfAbsent(format, key -> GamePipelines.compiled(
                RenderPipeline.builder()
                    .withBindGroupLayout(GamePipelines.sampler(BindGroupLayout.builder(), "Source").build())
                    .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer",
                        "pipeline/pack_downsample_" + key.name().toLowerCase(Locale.ROOT)))
                    .withVertexShader(DOWNSAMPLE_SHADER)
                    .withFragmentShader(DOWNSAMPLE_SHADER)
                    .withColorTargetState(GamePipelines.target(Optional.empty(), key, ColorTargetState.WRITE_ALL))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                    .withCull(false)
                    .build(), null, key));
            if (pipeline == null) {
                return;
            }
            var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            for (int level = 1; level < levels.length; level++) {
                var source = levels[level - 1];
                var descriptor = RenderPassDescriptor.builder(() -> "Amethyst mipmaps colortex" + index)
                    .withColorAttachment(levels[level]);
                try (var pass = encoder.createRenderPass(descriptor.build())) {
                    pass.setPipeline(pipeline);
                    GamePipelines.texture(pass, "Source", source, linear);
                    pass.draw(3, 1, 0, 0);
                }
            }
        }

        /** Receives the view and sampler resolved for one sampler name. */
        private interface SamplerSink {
            void set(String sampler, GpuTextureView view, GpuSampler filter);
        }

        private void bindSamplers(RenderPass renderPass, Pass pass,
                GpuTextureView mainColor, GpuTextureView mainDepth) {
            resolveSamplers(pass, mainColor, mainDepth,
                (sampler, view, filter) -> GamePipelines.texture(renderPass, sampler, view, filter));
        }

        /**
         * Whether an earlier program of the pass's group wrote the buffer a sampler names: as in Iris, the pack's
         * texture for a colortex stands in for the buffer only until the buffer is first written.
         */
        private boolean writtenBefore(Pass pass, String group, String sampler) {
            if (!sampler.startsWith("colortex")) {
                return false;
            }
            int buffer;
            try {
                buffer = Integer.parseInt(sampler.substring("colortex".length()));
            } catch (NumberFormatException exception) {
                return false;
            }
            var order = new ArrayList<Pass>(packPrepare);
            order.addAll(passes);
            for (var earlier : order) {
                // A pass's compute programs run just before its own program; the final program comes after all.
                if (earlier == pass || earlier.name().equals(pass.name())) {
                    return false;
                }
                if (earlier.compiled() != null && group.equals(textureGroup(earlier.name()))) {
                    for (int target : earlier.targets()) {
                        if (target == buffer) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private void resolveSamplers(Pass pass, GpuTextureView mainColor, GpuTextureView mainDepth, SamplerSink sink) {
            var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            var ownTextures = staticOverrides.get(pass);
            if (ownTextures == null) {
                String group = textureGroup(pass.name);
                ownTextures = group == null || (stageTextures.isEmpty() && customTextures.isEmpty()) ? Map.of()
                    : PackPassPlan.overrides(pass.samplers, n -> packTexture(group, n, pass.types.get(n)),
                        n -> writtenBefore(pass, group, n));
                staticOverrides.put(pass, ownTextures);
            }
            for (var sampler : pass.samplers) {
                GpuTextureView view;
                var filter = linear;
                var own = ownTextures.get(sampler);
                if (sampler.equals(PackTranslator.FOCUS_SAMPLER) || sampler.equals("amethystPreviousFocus")) {
                    view = focusValid ? focusViews[focusIndex] : whiteView;
                    filter = nearest;
                } else if (sampler.equals(PackTranslator.SMOOTH_SAMPLER) || sampler.equals("amethystPreviousSmooth")) {
                    view = smoothValid ? smoothViews[smoothIndex] : whiteView;
                    filter = nearest;
                } else if (own != null) {
                    view = own.view();
                    filter = own.sampler();
                } else if ("sampler3D".equals(pass.types.get(sampler))) {
                    view = whiteView;
                } else if (sampler.equals("MainColor")) {
                    view = mainColor;
                } else if (sampler.equals("MainDepth")) {
                    view = mainDepth;
                    filter = nearest;
                } else if (sampler.equals("MainDepthOpaque")) {
                    view = mainDepth;
                    filter = nearest;
                } else if (sampler.equals("dhDepthTex") || sampler.equals("dhDepthTex0")) {
                    view = dhDepth0View != null ? dhDepth0View : whiteView;
                    filter = nearest;
                } else if (sampler.equals("dhDepthTex1")) {
                    view = dhDepth1View != null ? dhDepth1View : whiteView;
                    filter = nearest;
                } else if (sampler.equals("amethystDistantAtlas")) {
                    view = LodModels.view();
                    filter = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true);
                } else if (sampler.equals("amethystBlockIds")) {
                    view = blockIdsView != null ? blockIdsView : blackView;
                    filter = nearest;
                } else if ((sampler.equals("gtexture") || sampler.equals("tex") || sampler.equals("texture"))
                        && albedo != null) {
                    view = albedo;
                    if (albedoSampler != null) {
                        filter = albedoSampler;
                    }
                } else if (sampler.equals("gtexture") || sampler.equals("tex") || sampler.equals("texture")) {
                    view = GameTextures.blocks();
                    filter = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST, true);
                } else if (sampler.equals("lightmap")) {
                    view = Minecraft.getInstance().gameRenderer.levelLightmap();
                } else if (sampler.equals("normals")) {
                    view = flatNormalView;
                    filter = nearest;
                } else if (sampler.equals("specular")) {
                    view = blackView;
                    filter = nearest;
                } else if (sampler.startsWith("colortex") && sampler.length() <= 10
                        && Character.isDigit(sampler.charAt(8))) {
                    int index = Integer.parseInt(sampler.substring(8));
                    var mips = mipmapsFor.get(pass.name);
                    if (mips != null && mips.get(index) && index < views.length && mipViews[index][read[index]] != null) {
                        view = mipViews[index][read[index]];
                        filter = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true);
                    } else {
                        view = index < views.length && views[index][read[index]] != null ? views[index][read[index]]
                            : whiteView;
                    }
                } else if (sampler.equals("depthtex1") || sampler.equals("depthtex2")) {
                    view = floorDepthView != null && dhPrograms && (pass == water || pass == lodWaterInside)
                        ? floorDepthView : depth1View;
                    filter = nearest;
                } else if (sampler.startsWith("depthtex")) {
                    view = depthView;
                    filter = nearest;
                } else if (SHADOW_DEPTH.contains(sampler) && shadowDepthView != null) {
                    // shadowtex1, or "shadow" beside OptiFine's watershadow, leaves translucent terrain out.
                    boolean opaque = sampler.equals("shadowtex1")
                        || sampler.equals("shadow") && pass.samplers.contains("watershadow");
                    view = packShadow == null ? shadowDepthView
                        : opaque && shadowTranslucentDrawn ? shadowZOpaqueView : shadowZView;
                    filter = nearest;
                } else if (sampler.equals("shadowcolor1") && shadowColor1View != null) {
                    view = shadowColor1View;
                } else if (SHADOW_COLOR.contains(sampler) && shadowColorView != null) {
                    view = shadowColorView;
                } else if (sampler.equals("noisetex")) {
                    var packNoise = textures == null ? null : textures.get(noiseSpec);
                    view = packNoise != null ? packNoise.view() : noiseView;
                    filter = packNoise != null ? packNoise.sampler()
                        : RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
                } else {
                    view = whiteView;
                }
                sink.set(sampler, view, filter);
            }
        }

        // A failed allocation can leave a texture without a view or just part of a target group.
        private static void closeTexture(GpuTexture texture, GpuTextureView view) {
            if (view != null) view.close();
            if (texture != null) texture.close();
        }

        private void closeTargets() {
            flipMasks.clear();
            for (int i = 0; i < focusTextures.length; i++) {
                closeTexture(focusTextures[i], focusViews[i]);
                focusTextures[i] = null;
                focusViews[i] = null;
            }
            for (int i = 0; i < smoothTextures.length; i++) {
                closeTexture(smoothTextures[i], smoothViews[i]);
                smoothTextures[i] = null;
                smoothViews[i] = null;
            }
            smoothIndex = 0;
            smoothValid = false;
            focusIndex = 0;
            focusValid = false;
            for (int i = 0; i < colors.length; i++) {
                for (int j = 0; j < 2; j++) {
                    if (mipViews[i][j] != null) {
                        mipViews[i][j].close();
                        mipViews[i][j] = null;
                    }
                    if (levelViews[i][j] != null) {
                        for (var level : levelViews[i][j]) {
                            if (level != null) level.close();
                        }
                        levelViews[i][j] = null;
                    }
                    closeTexture(colors[i][j], views[i][j]);
                    views[i][j] = null;
                    colors[i][j] = null;
                }
            }
            closeTexture(depth, depthView);
            closeTexture(depth1, depth1View);
            closeTexture(dhDepth0, dhDepth0View);
            closeTexture(dhDepth1, dhDepth1View);
            closeTexture(floorDepth, floorDepthView);
            floorDepth = null;
            floorDepthView = null;
            depth = depth1 = dhDepth0 = dhDepth1 = null;
            depthView = depth1View = dhDepth0View = dhDepth1View = null;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            job.close();
            distantWay.close();
            nearWay.close();
            if (storage != null) {
                storage.close();
                storage = null;
            }
            closeTargets();
            closeWorldDepth();
            if (distantDepthParams != null) {
                distantDepthParams.close();
                distantDepthParams = null;
            }
            closeTexture(blockIds, blockIdsView);
            closeTexture(shadowDepth, shadowDepthView);
            closeTexture(shadowColor, shadowColorView);
            closeTexture(shadowZ, shadowZView);
            closeTexture(shadowZOpaque, shadowZOpaqueView);
            closeTexture(shadowColor1, shadowColor1View);
            if (shadowMatrix != null) shadowMatrix.close();
            closeTexture(noise, noiseView);
            closeTexture(white, whiteView);
            closeTexture(flatNormal, flatNormalView);
            closeTexture(black, blackView);
            if (frame != null) frame.close();
            staticOverrides.clear();
            if (textures != null) {
                textures.close();
                textures = null;
            }
            if (levelIds != null) {
                levelIds.close();
                levelIds = null;
            }
            if (bodyIds != null) {
                bodyIds.close();
                bodyIds = null;
            }
            if (handIds != null) {
                handIds.close();
                handIds = null;
            }

            SOURCES.keySet().removeIf(id -> id.getPath().startsWith(prefix));
            PackGeometry.forget("amethyst_renderer:" + prefix);
        }
    }
}
