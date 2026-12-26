package dev.voidclient.amethyst;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.resources.Identifier;

/**
 * Draws opaque distant terrain with fog, and writes depth so that nearer hills hide farther ones. This must
 * not use {@code RenderPipelines}, which registers the pipeline on startup.
 */
public final class HorizonPipeline {
    // Fabric Loader does not load a mod's assets without Fabric API, so the shaders are supplied from here.
    /**
     * The distant fog matches the game's at the render distance and grows more slowly from there. Closer it would be
     * the thicker of the two, a pale sheet beside the real terrain wherever distant terrain stands in for chunks not
     * built yet, so the game's own range is used there. It comes in the fog block's sky and cloud ends.
     */
    private static final String FOG_RANGE = """
        vec2 amethystFogFor(float at) {
            vec2 own = vec2(FogEnvironmentalStart, FogEnvironmentalEnd), game = vec2(FogSkyEnd, FogCloudsEnd);
            if (game.y <= game.x || own.y <= own.x) return own;
            return (at - game.x) / (game.y - game.x) < (at - own.x) / (own.y - own.x) ? game : own;
        }
        """;

    private static final Identifier FAR_SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer", "core/far_world");

    /** The part of its reach from which voxel terrain fades out, as {@link #FADE} has it. */
    static final double FADE_START = 0.91;

    private static final String FAR_VERTEX = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        #include <minecraft:dynamictransforms.glsl>
        #include <minecraft:projection.glsl>

        layout(location = 0) in vec3 Position;
        layout(location = 1) in vec4 Color;

        layout(location = 0) out vec4 vertexColor;
        layout(location = 1) out float vertexDistance;

        void main() {
            vec3 position = Position + ModelOffset;
            gl_Position = ProjMat * (ModelViewMat * vec4(position, 1.0));
            vertexColor = Color * ColorModulator;
            vertexDistance = length(position);
        }
        """;

    /** Shows exactly the pixels that the edge of the voxel terrain leaves out; TextureMat[0][3] is that one's reach. */
    private static final String FAR_FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        #include <minecraft:fog.glsl>
        #include <minecraft:dynamictransforms.glsl>

        layout(location = 0) in vec4 vertexColor;
        layout(location = 1) in float vertexDistance;

        layout(location = 0) out vec4 fragColor;

        void main() {
            float reach = TextureMat[0][3];
            float edge = 1.0 - smoothstep(reach * 0.91, reach, vertexDistance);
            float threshold = fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))));
            if (threshold < edge) discard;
            fragColor = apply_fog(vertexColor, vertexDistance, vertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
        }
        """;

    /** The height field out to the edge of the world. */
    public static final RenderPipeline FAR_PIPELINE = RenderPipeline.builder()
        .withBindGroupLayout(BindGroupLayouts.GLOBALS)
        .withBindGroupLayout(BindGroupLayouts.FOG)
        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer", "pipeline/far_world"))
        .withVertexShader(FAR_SHADER)
        .withFragmentShader(FAR_SHADER)
        .withColorTargetState(ColorTargetState.DEFAULT)
        .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
        .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
        .withDepthStencilState(DepthStencilState.DEFAULT)
        .withCull(false)
        .build();

    private static final Identifier VOXEL_SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer", "core/voxel_lod");

    /** One 16-byte instance per face, expanded to a quad from the vertex index. */
    private static final Identifier VOXEL_CLEAR_SHADER =
        Identifier.fromNamespaceAndPath("amethyst_renderer", "core/voxel_lod_clear");

    /**
     * Whether a see-through face is a side face on its unit's edge where no finer unit lies next to it, as
     * {@code mask} (TextureMat[0][1]) says: 1 toward -z, 2 +z, 4 -x, 8 +x. The mesher keeps the top layer's edge
     * faces to cover the step down to a finer neighbor's surface; beside a unit as coarse or coarser, or none, the
     * face would only show through the water as a dark line. Such a face is drawn as a point, which covers nothing.
     */
    static final String SHARED_EDGE = """
        bool amethystSharedEdge(uint a, float mask) {
            uint face = (a >> 23) & 7u;
            uint x = a & 127u;
            uint z = (a >> 16) & 127u;
            int same = int(mask + 0.5);
            return face == 2u && z == 0u && (same & 1) != 0 || face == 3u && z == 127u && (same & 2) != 0
                || face == 4u && x == 0u && (same & 4) != 0 || face == 5u && x == 127u && (same & 8) != 0;
        }
        // The chunk a face belongs to, in chunks from the unit's corner. Sides on a chunk border count from inside
        // their own block, or half of their pixels would go with the chunk next to them.
        vec2 amethystCellOf(uvec4 q, vec2 xz) {
            uint face = (q.x >> 23) & 7u;
            vec2 normal = (q.y >> 31) != 0u || face < 2u ? vec2(0.0) : face == 2u ? vec2(0.0, -1.0)
                : face == 3u ? vec2(0.0, 1.0) : face == 4u ? vec2(-1.0, 0.0) : vec2(1.0, 0.0);
            return (xz - normal * 0.05) / 16.0;
        }
        // Distant water tops beside chunks the game draws carry those sides in color bits 24-27 and reach a hair
        // under the real water, so the seam between the two leaves no pixel uncovered.
        vec3 amethystShoreOverlap(uvec4 q, vec2 factors) {
            if (((q.x >> 23) & 7u) != 1u || ((q.y >> 26) & 15u) != 12u) return vec3(0.0);
            uint sides = (q.w >> 24) & 15u;
            const float reach = 1.0 / 32.0;
            float x = ((sides & 1u) != 0u && factors.x < 0.5 ? -reach : 0.0) + ((sides & 2u) != 0u && factors.x > 0.5 ? reach : 0.0);
            float z = ((sides & 4u) != 0u && factors.y < 0.5 ? -reach : 0.0) + ((sides & 8u) != 0u && factors.y > 0.5 ? reach : 0.0);
            // Bits 28-31: whole blocks a coarse level's rounding put the water plane above the sea.
            return vec3(x, -float(q.w >> 28), z);
        }
        """;

    // A height-grid instance spans one or more chunks. Corner order matches the voxel top triangle strip.
    static final String SHAPE_POSITION = """
        // The layer of a voxel face: 9 bits, and 3 more above the texture number for worlds taller than 512 blocks.
        float amethystLodHeight(uvec4 q) {
            return float(((q.x >> 7) & 511u) | (((q.z >> 14) & 7u) << 9));
        }
        vec3 amethystShapePosition(uvec4 q, int corner) {
            uint edge = (q.y >> 12) & 7u;
            float size = float(16u << ((q.y >> 9) & 7u));
            vec2 uv = vec2(float(corner >> 1), float(corner & 1));
            if (edge == 1u || edge == 2u) uv.y = edge == 1u ? 0.0 : 1.0;
            if (edge == 3u || edge == 4u) uv.x = edge == 3u ? 0.0 : 1.0;
            vec2 xz = vec2(float(q.x & 127u), float((q.x >> 16) & 127u)) * 16.0 + uv * size;
            uint h = corner == 0 ? q.x >> 7 : corner == 1 ? q.z >> 14 : corner == 2 ? q.z >> 23 : q.y;
            float fraction = float((q.w >> (24u + 2u * uint(corner))) & 3u) * 0.25;
            return vec3(xz.x, float(h & 511u) + fraction, xz.y);
        }
        """;

    // Both the pack and its depth textures redraw the faces. Decode shape grids,
    // water edge masks and sub-block insets identically for color and depth.
    static final String PACK_POSITION = """
        uniform usamplerBuffer AmethystFaces;
        // Indexed quads, as the game's own distant pipelines draw them: millions of strips of four vertices, one
        // instance each, took several times as long.
        #ifdef AMETHYST_FAR
        // The height field of FarWorld: a texel for each vertex, handed on as the top face of a block.
        uvec4 amethystPoint = texelFetch(AmethystFaces, gl_VertexIndex);
        uint amethystWaterDepth = amethystPoint.z >> 24;
        #ifdef AMETHYST_DISTANT_CLEAR
        uvec4 Quad = uvec4(0x80800000u, 0x010F0000u | (12u << 26), amethystPoint.w, amethystPoint.z & 0xFFFFFFu);
        #else
        uvec4 Quad = uvec4(0x80800000u, 0x010F0000u | ((amethystPoint.y >> 24) << 26), amethystPoint.w, amethystPoint.y & 0xFFFFFFu);
        #endif
        #else
        uvec4 Quad = texelFetch(AmethystFaces, gl_VertexIndex >> 2);
        #endif
        int amethystLodCorner() {
            return int[4](1, 3, 2, 0)[gl_VertexIndex & 3];
        }
        const vec3 amethystLodNormals[6] = vec3[6](vec3(0, -1, 0), vec3(0, 1, 0), vec3(0, 0, -1),
            vec3(0, 0, 1), vec3(-1, 0, 0), vec3(1, 0, 0));
        uint amethystLodFace() {
            return (Quad.x >> 23) & 7u;
        }
        """ + SHARED_EDGE + SHAPE_POSITION + """
        vec3 amethystLodPosition() {
        #ifdef AMETHYST_FAR
            float cell = amethystTextureMat[0][0];
            ivec2 at = ivec2(gl_VertexIndex % %1$d, gl_VertexIndex / %1$d), inner = clamp(at, ivec2(1), ivec2(%1$d - 2));
            float height = uintBitsToFloat(amethystPoint.x);
            #ifndef AMETHYST_DISTANT_CLEAR
            // The bed under the water, and the hanging edge that closes gaps to tiles of other sizes.
            height -= float(amethystWaterDepth) + (at != inner ? max(32.0, cell / 8.0) : 0.0);
            #endif
            return amethystModelOffset + vec3(float(inner.x - 1) * cell, height, float(inner.y - 1) * cell);
        #else
            uint a = Quad.x;
            uint b = Quad.y;
            if ((b >> 31) != 0u) {
                return amethystModelOffset + amethystShapePosition(Quad, amethystLodCorner());
            }
            vec3 origin = vec3(float(a & 127u), amethystLodHeight(Quad), float((a >> 16) & 127u));
            uint face = amethystLodFace();
            float inset = float((a >> 26) & 15u) / 16.0;
            float first = float((b & 127u) + 1u);
            float second = float(((b >> 7) & 511u) + 1u);
            vec3 u;
            vec3 v;
            if (face == 0u) { u = vec3(0.0, 0.0, second); v = vec3(first, 0.0, 0.0); }
            else if (face == 1u) { origin.y += 1.0; u = vec3(first, 0.0, 0.0); v = vec3(0.0, 0.0, second); }
            else if (face == 2u) { u = vec3(first, 0.0, 0.0); v = vec3(0.0, second, 0.0); }
            else if (face == 3u) { origin.z += 1.0; u = vec3(0.0, second, 0.0); v = vec3(first, 0.0, 0.0); }
            else if (face == 4u) { u = vec3(0.0, second, 0.0); v = vec3(0.0, 0.0, first); }
            else { origin.x += 1.0; u = vec3(0.0, 0.0, first); v = vec3(0.0, second, 0.0); }
            int corner = amethystLodCorner();
            vec3 local = origin + ((corner & 1) != 0 ? v : vec3(0.0)) + ((corner & 2) != 0 ? u : vec3(0.0));
        #ifdef AMETHYST_DISTANT_CLEAR
            if (amethystSharedEdge(a, amethystTextureMat[0][1])) {
                local = origin;
            }
        #endif
            return amethystModelOffset + local * amethystTextureMat[0][0] - amethystLodNormals[face] * inset
                + amethystShoreOverlap(Quad, vec2(float(corner >> 1), float(corner & 1)));
        #endif
        }
        """.replace("%1$d", Integer.toString(FarWorld.ROWS));

    // Screen-space coverage keeps the depth buffer, water and pack redraws in sync without alpha blending
    // opaque blocks. The threshold is stable between frames, including when a pack uses TAA.
    static final String FADE = """
        void amethystFade(float opacity, float reach, float away) {
            float edge = 1.0 - smoothstep(reach * 0.91, reach, away);
            if (opacity < 1.0 || edge < 1.0) {
                float threshold = fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))));
                // Outgoing meshes use -1-t and draw the exact complement of their replacements.
                if (threshold >= edge || (opacity < 0.0 ? threshold < (-1.0 - opacity) * edge
                                                        : threshold >= opacity * edge)) discard;
            }
        }
        // The exact complement, for the height field past the edge, which ends the same way at its own.
        void amethystFarFade(float end, float reach, float away) {
            float edge = 1.0 - smoothstep(reach * 0.91, reach, away), last = 1.0 - smoothstep(end * 0.91, end, away);
            float threshold = fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))));
            if (threshold < edge || threshold >= last) discard;
        }
        """;

    /**
     * Leaves out the chunks of a finest-level unit that the game has begun to draw, one bit each, from this frame on.
     * Building the mesh without them takes a moment, during which both waters showed on top of each other: a
     * brighter strip along the front of the real terrain while flying. {@code cell} counts chunks from the unit's corner.
     * See-through faces go by TextureMat[2], solid ones by TextureMat[3], which waits for the real sea floor.
     */
    static final String HAND_OVER = """
        void amethystHandOver(vec4 drawn, vec2 cell) {
            ivec2 at = ivec2(floor(cell));
            if (drawn == vec4(0.0) || at.x < 0 || at.y < 0 || at.x > 7 || at.y > 7) return;
            int bit = at.y * 8 + at.x;
            if (((int(drawn[bit >> 4]) >> (bit & 15)) & 1) != 0) discard;
        }
        """;

    static final String VOXEL_VERTEX = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        #include <minecraft:fog.glsl>
        #include <minecraft:dynamictransforms.glsl>
        #include <minecraft:projection.glsl>

        uniform usamplerBuffer Faces;
        // Millions of small faces: every number handed to the fragments costs more than reading the face again there.
        layout(location = 0) flat out uint quadIndex;
        layout(location = 1) out float vertexDistance;
        layout(location = 2) out vec2 voxelUv;
        #ifdef TRANSLUCENT
        layout(location = 3) out vec2 cell;
        #endif
        const vec3 NORMAL[6] = vec3[6](vec3(0, -1, 0), vec3(0, 1, 0), vec3(0, 0, -1), vec3(0, 0, 1),
            vec3(-1, 0, 0), vec3(1, 0, 0));

        """ + SHARED_EDGE + SHAPE_POSITION + """
        void main() {
            uvec4 Quad = texelFetch(Faces, gl_VertexIndex >> 2);
            uint a = Quad.x;
            uint b = Quad.y;
            uint face = (a >> 23) & 7u;
            // Remap QUADS (0,1,2 / 2,3,0) to the original strip diagonal and winding.
            const int ORDER[4] = int[4](1, 3, 2, 0);
            int corner = ORDER[gl_VertexIndex & 3];
            vec3 position;
            if ((b >> 31) != 0u) {
                vec3 grid = amethystShapePosition(Quad, corner);
                position = ModelOffset + grid;
                voxelUv = grid.xz * 0.25;
            } else {
                vec3 local = vec3(float(a & 127u), amethystLodHeight(Quad), float((a >> 16) & 127u));
                vec3 normal = NORMAL[face];
                local += max(normal, vec3(0));
            #ifdef TRANSLUCENT
                if (amethystSharedEdge(a, TextureMat[0][1])) corner = 0;
            #endif
                float first = float((b & 127u) + 1u);
                float second = float(((b >> 7) & 511u) + 1u);
                vec2 factors = vec2(float(corner >> 1), float(corner & 1));
                if (face == 0u || face == 3u || face == 4u) factors = factors.yx;
                vec2 span = vec2(first, second) * factors;
                if (face <= 1u) {
                    local.xz += span;
                    voxelUv = local.xz;
                } else if (face <= 3u) {
                    local.xy += span;
                    voxelUv = vec2(local.x, -local.y);
                } else {
                    local.zy += span;
                    voxelUv = vec2(local.z, -local.y);
                }
                float inset = float((a >> 26) & 15u) / 16.0;
                position = ModelOffset + local * TextureMat[0][0] - normal * inset
                    + amethystShoreOverlap(Quad, vec2(float(corner >> 1), float(corner & 1)));
            }
            gl_Position = ProjMat * (ModelViewMat * vec4(position, 1.0));
            vertexDistance = length(position);
        #ifdef TRANSLUCENT
            cell = amethystCellOf(Quad, position.xz - ModelOffset.xz);
        #endif

            quadIndex = uint(gl_VertexIndex >> 2);
        }
        """;
    static final String VOXEL_FRAGMENT = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        #include <minecraft:fog.glsl>

        #include <minecraft:dynamictransforms.glsl>

        uniform sampler2D Sampler0;

        uniform sampler2D Sampler2;
        uniform usamplerBuffer Faces;
        layout(location = 0) flat in uint quadIndex;
        layout(location = 1) in float vertexDistance;
        layout(location = 2) in vec2 voxelUv;
        #ifdef TRANSLUCENT
        layout(location = 3) in vec2 cell;
        #endif
        const float SHADE[6] = float[6](0.5, 1.0, 0.8, 0.8, 0.6, 0.6);

        layout(location = 0) out vec4 fragColor;

        """ + FADE + HAND_OVER + SHARED_EDGE + FOG_RANGE + """
        #ifndef TRANSLUCENT
        // Where on its unit the pixel lies, in blocks, from the texture position the vertices give.
        vec2 amethystPlace(uvec4 q, vec2 uv) {
            if ((q.y >> 31) != 0u) return uv * 4.0;
            uint face = (q.x >> 23) & 7u;
            float inset = float((q.x >> 26) & 15u) / 16.0;
            vec2 at = vec2(float(q.x & 127u), float((q.x >> 16) & 127u));
            vec2 place = face <= 1u ? uv : face <= 3u ? vec2(uv.x, face == 3u ? at.y + 1.0 : at.y)
                : vec2(face == 5u ? at.x + 1.0 : at.x, uv.x);
            vec2 normal = face == 2u ? vec2(0.0, -1.0) : face == 3u ? vec2(0.0, 1.0) : face == 4u ? vec2(-1.0, 0.0)
                : face == 5u ? vec2(1.0, 0.0) : vec2(0.0);
            return place * TextureMat[0][0] - normal * inset;
        }
        #endif
        void main() {
            amethystFade(TextureMat[0][2], TextureMat[0][3], vertexDistance);
            uvec4 material = texelFetch(Faces, int(quadIndex));
        #ifdef TRANSLUCENT
            amethystHandOver(TextureMat[2], cell);
        #else
            if (TextureMat[3] != vec4(0.0)) {
                amethystHandOver(TextureMat[3], amethystCellOf(material, amethystPlace(material, voxelUv)));
            }
        #endif
            // Lighting is constant across the face. Decode only surviving fragments.
            uint a = material.x, b = material.y, face = (a >> 23) & 7u;
            uint tile = material.z & 16383u;
            vec2 tileOrigin = vec2(float(tile % 128u), float(tile / 128u)) * (16.0 / 2048.0);
            uint light = (b >> 16) & 255u;
            vec2 lightUv = clamp(vec2(float(light >> 4), float(light & 15u)) / 16.0 + 0.5 / 16.0,
                vec2(0.5 / 16.0), vec2(15.5 / 16.0));
            vec3 lightColor = textureLod(Sampler2, lightUv, 0.0).rgb;
            vec4 vertexColor = vec4(lightColor * SHADE[face], 1.0) * ColorModulator;
            uint c = material.w;
            vec3 baseTint = vec3(float((c >> 16) & 255u), float((c >> 8) & 255u), float(c & 255u)) / 255.0;
            bool full = ((b >> 24) & 1u) != 0u;
            bool partial = (a >> 31) != 0u;
            vec3 tint = full || partial ? baseTint : vec3(1.0);
            uint flags = ((a >> 30) & 1u) | (partial ? 2u : 0u);
            const float scale = 16.0 / 2048.0;
            vec2 uv = tileOrigin + fract(voxelUv) * scale;
            // Gradients come from the unwrapped coordinate, so mipmaps stay right across tile repeats.
            float footprint = scale;
        #ifndef TRANSLUCENT
            // A modest mip bias retains bark and foliage variation in the nearest terrain bands.
            footprint *= mix(1.0, 0.625, TextureMat[1][0]);
        #endif
            vec4 texel = textureGrad(Sampler0, uv, dFdx(voxelUv) * footprint, dFdy(voxelUv) * footprint);
        #ifdef TRANSLUCENT
            if (texel.a < 0.02) {
                discard;
            }
        #else
            // Mipmap alpha is coverage: thin plants fade out with distance, dense leaves become solid.
            if ((flags & 1u) != 0u && texel.a < 0.5) {
                discard;
            }
        #endif
            vec3 color = tint;
            if ((flags & 2u) != 0u && textureLod(Sampler0, uv, 0.0).a < 0.99) {
                color = vec3(1.0);
            }
            vec4 result = vec4(texel.rgb * color, 1.0) * vertexColor;
        #ifdef TRANSLUCENT
            result.a = max(texel.a, 0.55);
        #endif
            vec2 amethystFogRange = amethystFogFor(vertexDistance);
            fragColor = apply_fog(result, vertexDistance, vertexDistance, amethystFogRange.x, amethystFogRange.y, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
        }
        """;

    /** The faces as a pack's programs read them, under a name of Amethyst's own. */
    static final BindGroupLayout PACK_FACES = BindGroupLayout.builder()
        .withUniform("AmethystFaces", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT).build();
    private static final BindGroupLayout FACES = BindGroupLayout.builder()
        .withUniform("Faces", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT).build();

    public static final RenderPipeline VOXEL_PIPELINE = RenderPipeline.builder()
        .withBindGroupLayout(BindGroupLayouts.FOG)
        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER2)
        .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer", "pipeline/voxel_lod"))
        .withVertexShader(VOXEL_SHADER)
        .withFragmentShader(VOXEL_SHADER)
        .withColorTargetState(ColorTargetState.DEFAULT)
        .withBindGroupLayout(FACES)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .withDepthStencilState(DepthStencilState.DEFAULT)
        .withCull(true)
        .build();

    /** Water, ice and stained glass in distant terrain, blended over what is behind them. */
    public static final RenderPipeline VOXEL_CLEAR_PIPELINE = RenderPipeline.builder()
        .withBindGroupLayout(BindGroupLayouts.FOG)
        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
        .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER2)
        .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer", "pipeline/voxel_lod_clear"))
        .withVertexShader(VOXEL_CLEAR_SHADER)
        .withFragmentShader(VOXEL_CLEAR_SHADER)
        .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
        .withBindGroupLayout(FACES)
        .withPrimitiveTopology(PrimitiveTopology.QUADS)
        .withDepthStencilState(new DepthStencilState(DepthStencilState.DEFAULT.depthTest(), false))
        .withCull(true)
        .build();

    private HorizonPipeline() {}

    /**
     * Distant terrain is drawn with depths far below the game's, so clouds always came out in front of it, also of
     * mountains taller than they are. Clouds beyond the render distance, where no real terrain is, use its depths
     * instead. Leaves a cloud shader it does not know, such as a resource pack's, as it is.
     */
    public static String clouds(String source) {
        String offset = "    vec3 CloudOffset;\n", position = "    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);\n";
        if (!source.contains(offset) || !source.contains(position)) return source;
        // The number fills what std140 leaves unused after the offset.
        return source.replace(offset, offset + "    float AmethystReach;\n").replace(position, position + """
                vec2 amethystCell = (vec2(cellX, cellZ) + 0.5) * CellSize.xz + CloudOffset.xz;
                if (AmethystReach > 0.0 && length(amethystCell) > AmethystReach + CellSize.x) gl_Position.z = %s;
            """.formatted(HorizonView.DEPTH_SCALE));
    }

    /** Returns the source of a distant terrain shader, or null for any other shader. */
    public static String shader(Identifier id, ShaderType type) {
        if (VOXEL_SHADER.equals(id)) {
            return type == ShaderType.VERTEX ? VOXEL_VERTEX : type == ShaderType.FRAGMENT ? VOXEL_FRAGMENT : null;
        }
        if (VOXEL_CLEAR_SHADER.equals(id)) {
            String source = type == ShaderType.VERTEX ? VOXEL_VERTEX : type == ShaderType.FRAGMENT ? VOXEL_FRAGMENT : null;
            return source == null ? null : source.replace("#extension GL_ARB_separate_shader_objects : require\n",
                "#extension GL_ARB_separate_shader_objects : require\n#define TRANSLUCENT\n");
        }
        if (FAR_SHADER.equals(id)) {
            return type == ShaderType.VERTEX ? FAR_VERTEX : type == ShaderType.FRAGMENT ? FAR_FRAGMENT : null;
        }
        return null;
    }
}
