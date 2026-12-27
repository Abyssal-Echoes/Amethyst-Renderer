package dev.voidclient.amethyst;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.resources.Identifier;

/**
 * The vertices of the game's terrain meshes: how shaders read them, how draws point at them, and how quads are marked
 * and sorted by the side they face. The layout differs between game versions.
 */
public final class TerrainVertices {
    /** Ints of one entry in the instance buffer: the section's position and its visibility. */
    static final int INSTANCE_INTS = 4;
    /** Whether each layer of a section has an entry of its own. */
    static final boolean INSTANCE_PER_LAYER = false;
    /** What a vertex shader needs to read {@code Position}, {@code Color}, {@code UV0}, {@code UV2} and the section's position. */
    static final String INPUT = """
        layout(location = 0) in vec3 Position;
        layout(location = 1) in vec4 Color;
        layout(location = 2) in vec2 UV0;
        layout(location = 3) in ivec2 UV2;
        layout(location = 4) in ivec3 ChunkPosition;
        layout(location = 5) in float ChunkVisibility;
        // How bright the game's corner shading and the face's direction left this corner; see SpriteCorners.
        float amethystBrightness() {
            uvec2 bits = (floatBitsToUint(UV0) >> 1u) & 15u;
            return float((bits.x << 4u) | bits.y) / 255.0;
        }
        // The block a vertex belongs to, counted from the section's corner; see SpriteCorners.
        vec3 amethystBlockOf() {
            uvec2 bits = (floatBitsToUint(UV0) >> 5u) & 7u;
            uint block = bits.x | (bits.y << 3u);
            return floor(Position) + vec3(uvec3(block, block >> 2u, block >> 4u) & 3u) - 2.0;
        }
        """;
    private static final int FACES = 6;
    private static final int UNCLASSIFIED = FACES;
    private static final int GROUPS = FACES + 1;
    private static final int MAX_SCRATCH_BYTES = 4 * 1024 * 1024;
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** The game's terrain programs, changed to read the section from the instance; see {@link #program}. */
    public static final Identifier SHADER = Identifier.fromNamespaceAndPath("amethyst_renderer", "core/terrain");
    private static final VertexFormat INSTANCE = VertexFormat.builder(1).addAttribute("ChunkPosition", GpuFormat.RGB32_SINT)
        .addAttribute("ChunkVisibility", GpuFormat.R32_FLOAT).build();
    /** Batched pipelines of the layers in order. The game of this version draws section by section. */
    public static final RenderPipeline[] PIPELINES = Arrays.stream(ChunkSectionLayer.values()).map(TerrainVertices::batched)
        .toArray(RenderPipeline[]::new);
    private static final Pattern SECTION_BLOCK = Pattern.compile(
        "layout\\s*\\(\\s*std140\\s*\\)\\s*uniform\\s+ChunkSection\\s*\\{[^}]*\\}\\s*;");

    private TerrainVertices() {}

    private static RenderPipeline batched(ChunkSectionLayer layer) {
        var game = layer.pipeline();
        var builder = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("amethyst_renderer", "pipeline/terrain_" + layer.label()))
            .withVertexShader(SHADER).withFragmentShader(SHADER)
            .withPolygonMode(game.getPolygonMode()).withCull(game.isCull())
            .withDepthStencilState(Optional.ofNullable(game.getDepthStencilState()))
            .withColorTargetState(game.getColorTargetState())
            .withPrimitiveTopology(game.getPrimitiveTopology())
            .withVertexBinding(0, game.getVertexFormatBinding(0)).withVertexBinding(1, INSTANCE)
            .withBindGroupLayout(GamePipelines.TERRAIN_INFO);
        for (var group : game.getBindGroupLayouts()) {
            if (group != BindGroupLayouts.CHUNK_SECTION) builder.withBindGroupLayout(group);
        }
        game.getShaderDefines().values().forEach((name, value) -> {
            if (value.contains(".")) builder.withShaderDefine(name, Float.parseFloat(value));
            else builder.withShaderDefine(name, Integer.parseInt(value));
        });
        game.getShaderDefines().flags().forEach(builder::withShaderDefine);
        return builder.build();
    }

    /** One of the game's terrain programs, also a resource pack's, with the section's numbers from the instance. */
    public static String program(String source, ShaderType type) {
        if (source == null) {
            return null;
        }
        String shared = "layout(std140) uniform TerrainUniform {\n    mat4 ModelViewMat;\n    ivec2 TextureSize;\n};\n";
        String changed = SECTION_BLOCK.matcher(source).replaceFirst(type == ShaderType.VERTEX
            ? shared + "in ivec3 ChunkPosition;\nin float ChunkVisibility;\nflat out float amethystVisibility;\n"
            : shared + "flat in float amethystVisibility;\n#define ChunkVisibility amethystVisibility\n");
        return type == ShaderType.VERTEX
            ? changed.replaceFirst("void\\s+main\\s*\\(\\s*\\)\\s*\\{", "$0\n    amethystVisibility = ChunkVisibility;") : changed;
    }

    /** Adds what {@link #INPUT} reads besides vertex attributes. */
    static BindGroupLayout.Builder addTo(BindGroupLayout.Builder layout) {
        return layout;
    }

    /** The bytes a slot's base vertex counts in. */
    static int unit(ChunkSectionLayer layer) {
        return DefaultVertexFormat.BLOCK.getVertexSize();
    }

    /** The first vertex of a draw. */
    static int baseVertex(TerrainMesh.Slot slot) {
        return slot.baseVertex();
    }

    /** Writes where a layer's data starts into its instance, for layouts whose shaders look it up. */
    static void putSource(int[] instances, int offset, TerrainMesh.Slot slot) {}

    static void bindInstances(RenderPass pass, GpuBufferSlice instances) {
        pass.setVertexBuffer(1, instances);
    }

    static void bindVertices(RenderPass pass, GpuBufferSlice vertices) {
        pass.setVertexBuffer(0, vertices);
    }

    private static final class Scratch {
        byte[] groups = new byte[0];
        byte[] vertices = new byte[0];
        final int[] counts = new int[GROUPS];
        final int[] cursor = new int[GROUPS];

        void reserve(int quads) {
            if (groups.length < quads) {
                groups = new byte[Math.max(1, Integer.highestOneBit(quads - 1) * 2)];
            }
        }

        void reserveVertices(int bytes) {
            if (vertices.length < bytes) {
                vertices = new byte[Integer.highestOneBit(bytes - 1) * 2];
            }
        }
    }

    /**
     * Marks each axis-aligned quad's direction in its vertex color alpha (248 + direction; other quads keep 255),
     * and when {@code reorder} is set also sorts the quads by direction and returns the ranges. The alpha changes
     * vanilla's colors by under 3 percent of alpha, which only nudges the cut-out threshold. Translucent terrain is
     * only marked: its quads are sorted through an index buffer, which leaves each quad's four vertices in place.
     */
    public static int[] group(MeshData mesh, boolean reorder) {
        return group(mesh, reorder, true);
    }

    /** Quads that face no axis are marked too, unless {@code slanted} is off; see {@link SlantedQuads}. */
    public static int[] group(MeshData mesh, boolean reorder, boolean slanted) {
        var state = mesh.drawState();
        if (state.format() != DefaultVertexFormat.BLOCK || state.primitiveTopology() != PrimitiveTopology.QUADS
                || reorder && mesh.indexBuffer() != null || state.vertexCount() < 4 || state.vertexCount() % 4 != 0) {
            opaque(mesh);
            return null;
        }
        int stride = state.format().getVertexSize();
        int quads = state.vertexCount() / 4;
        int bytes = state.vertexCount() * stride;
        var vertices = mesh.vertexBuffer().order(ByteOrder.nativeOrder());
        if (bytes > MAX_SCRATCH_BYTES || bytes != vertices.remaining() || vertices.isReadOnly()) {
            opaque(mesh);
            return null;
        }
        int quadBytes = 4 * stride;
        int positionOffset = state.format().getElement(DefaultVertexFormat.POSITION_SEMANTIC_NAME).offset();
        var colorElement = state.format().getElement("Color");
        int colorOffset = colorElement == null ? -1 : colorElement.offset() + 3;
        var uvElement = state.format().getElement("UV0");
        int uvOffset = uvElement == null ? -1 : uvElement.offset();
        int start = vertices.position();
        var scratch = SCRATCH.get();
        scratch.reserve(quads);
        int[] counts = scratch.counts;
        Arrays.fill(counts, 0);
        int previous = -1;
        boolean alreadyGrouped = true;
        for (int quad = 0; quad < quads; quad++) {
            int group = classify(vertices, start + quad * quadBytes + positionOffset, stride);
            int mark = group < FACES ? DirectionalTerrain.NORMAL_ALPHA + group
                : slanted ? SlantedQuads.alpha(vertices, start + quad * quadBytes + positionOffset, stride) : -1;
            int brightness = -1;
            if (colorOffset >= 0) {
                // Until here the alpha holds the corner's brightness, which moves to the texture coordinates.
                for (int vertex = 0; vertex < 4; vertex++) {
                    int alpha = start + quad * quadBytes + vertex * stride + colorOffset;
                    brightness = brightness & ~(255 << 8 * vertex) | (vertices.get(alpha) & 255) << 8 * vertex;
                    vertices.put(alpha, (byte) mark); // -1 is 255.
                }
            }
            if (uvOffset >= 0) {
                SpriteCorners.mark(vertices, start + quad * quadBytes + uvOffset, stride, brightness,
                    start + quad * quadBytes + positionOffset);
            }
            scratch.groups[quad] = (byte) group;
            counts[group]++;
            alreadyGrouped &= previous <= group;
            previous = group;
        }
        if (!reorder || counts[UNCLASSIFIED] == quads) {
            return null;
        }

        int[] offsets = new int[GROUPS + 1];
        for (int group = 0; group < GROUPS; group++) {
            offsets[group + 1] = offsets[group] + counts[group];
        }
        if (!alreadyGrouped) {
            scratch.reserveVertices(bytes);
            int[] cursor = scratch.cursor;
            System.arraycopy(offsets, 0, cursor, 0, GROUPS);
            // Adjacent faces with the same normal can be copied in one contiguous transfer.
            for (int quad = 0; quad < quads; ) {
                int group = scratch.groups[quad];
                int end = quad + 1;
                while (end < quads && scratch.groups[end] == group) {
                    end++;
                }
                vertices.get(start + quad * quadBytes, scratch.vertices, cursor[group] * quadBytes,
                    (end - quad) * quadBytes);
                cursor[group] += end - quad;
                quad = end;
            }
            vertices.put(start, scratch.vertices, 0, bytes);
        }
        return offsets;
    }

    /** Takes the brightness out of the alpha of a mesh that is not marked. */
    private static void opaque(MeshData mesh) {
        var state = mesh.drawState();
        var color = state.format().getElement("Color");
        var vertices = mesh.vertexBuffer();
        if (color == null || vertices.isReadOnly()) return;
        int stride = state.format().getVertexSize();
        for (int at = vertices.position() + color.offset() + 3; at < vertices.limit(); at += stride) {
            vertices.put(at, (byte) 255);
        }
    }

    private static int classify(ByteBuffer data, int a, int stride) {
        int b = a + stride;
        int c = b + stride;
        int d = c + stride;
        for (int axis = 0; axis < 3; axis++) {
            int offset = axis * Float.BYTES;
            float plane = data.getFloat(a + offset);
            // Keep geometry outside the conservative section bounds and any
            // non-axis-aligned quad in the unconditional draw range.
            if (!(plane >= -1.0F && plane <= 17.0F) || plane != data.getFloat(b + offset)
                    || plane != data.getFloat(c + offset) || plane != data.getFloat(d + offset)) {
                continue;
            }
            int u = ((axis + 1) % 3) * Float.BYTES;
            int v = ((axis + 2) % 3) * Float.BYTES;
            float au = data.getFloat(a + u);
            float av = data.getFloat(a + v);
            float bu = data.getFloat(b + u) - au;
            float bv = data.getFloat(b + v) - av;
            float cu = data.getFloat(c + u) - au;
            float cv = data.getFloat(c + v) - av;
            float du = data.getFloat(d + u) - au;
            float dv = data.getFloat(d + v) - av;
            float first = bu * cv - bv * cu;
            float second = cu * dv - cv * du;
            if (first > 0.0F && second > 0.0F) return axis * 2;
            if (first < 0.0F && second < 0.0F) return axis * 2 + 1;
        }
        return UNCLASSIFIED;
    }
}
