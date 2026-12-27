package dev.voidclient.amethyst;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PulledFormats;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/**
 * The vertices of the game's terrain meshes: how shaders read them, how draws point at them, and how quads are marked
 * and sorted by the side they face. The layout differs between game versions.
 *
 * <p>This version has no vertex attributes. A layer's data is a list of faces, 32 bytes each with its offset, color,
 * light and the number of its quad, and after them the quads, 128 bytes each with the corners' positions and texture
 * coordinates. Equal faces share a quad. Shaders look both up by vertex number, from where the instance says they start.
 */
public final class TerrainVertices {
    /** Ints of one entry in the instance buffer: the section's position, its visibility and where its data starts. */
    static final int INSTANCE_INTS = DefaultVertexFormat.CHUNK_DATA_INSTANCED.getVertexSize() / Integer.BYTES;
    /** Whether each layer of a section has an entry of its own. */
    static final boolean INSTANCE_PER_LAYER = true;
    /** What a vertex shader needs to read {@code Position}, {@code Color}, {@code UV0}, {@code UV2} and the section's position. */
    static final String INPUT = """
        layout(location = 0) in ivec3 ChunkPosition;
        layout(location = 1) in float ChunkVisibility;
        layout(location = 2) in ivec2 BufferStartOffsets;
        uniform usamplerBuffer TerrainVertexBuffer;
        int amethystFaceStart = BufferStartOffsets.x + (gl_VertexIndex >> 2) * 2;
        int amethystCorner = gl_VertexIndex & 3;
        uvec4 amethystFace0 = texelFetch(TerrainVertexBuffer, amethystFaceStart);
        uvec4 amethystFace1 = texelFetch(TerrainVertexBuffer, amethystFaceStart + 1);
        int amethystQuadStart = BufferStartOffsets.y + int(amethystFace1.y) * 8 + amethystCorner * 2;
        vec4 amethystVertex = uintBitsToFloat(texelFetch(TerrainVertexBuffer, amethystQuadStart));
        uint amethystLight = (amethystCorner < 2 ? amethystFace0.w : amethystFace1.x) >> (16u * uint(amethystCorner & 1));
        vec3 Position = amethystVertex.xyz + (vec3(uvec3(amethystFace0.x, amethystFace0.x >> 8u, amethystFace0.x >> 16u)
            & 255u) - 7.0) / 15.0;
        vec4 Color = vec4(vec3(uvec3(amethystFace0.y >> 8u, amethystFace0.y >> 16u, amethystFace0.y >> 24u) & 255u) / 255.0
            * (float((amethystFace0.z >> (8u * uint(amethystCorner))) & 255u) / 255.0), float(amethystFace0.y & 255u) / 255.0);
        vec2 UV0 = vec2(amethystVertex.w, uintBitsToFloat(texelFetch(TerrainVertexBuffer, amethystQuadStart + 1).x));
        ivec2 UV2 = ivec2(uvec2(amethystLight, amethystLight >> 8u) & 255u);
        // How bright the game's corner shading and the face's direction left this corner.
        float amethystBrightness() {
            return float((amethystFace0.z >> (8u * uint(amethystCorner))) & 255u) / 255.0;
        }
        // The block a vertex belongs to, counted from the section's corner. The face's place can be off by a plant's shift.
        vec3 amethystBlockOf() {
            return floor((vec3(uvec3(amethystFace0.x, amethystFace0.x >> 8u, amethystFace0.x >> 16u) & 255u) - 7.0) / 15.0 + 0.5);
        }
        """;
    private static final int TEXEL = 16;
    private static final int FACE = PulledFormats.TERRAIN_FACE_SIZE;
    private static final int QUAD = PulledFormats.TERRAIN_BAKED_QUAD_SIZE;
    private static final int CORNER = PulledFormats.TERRAIN_BAKED_QUAD_VERTEX_SIZE;
    /** The game leaves this byte before the color unused; it takes what other versions keep in the color's alpha. */
    private static final int MARK_OFFSET = PulledFormats.TERRAIN_FACE_COLOR_OFFSET - 1;
    private static final int FACES = 6;
    private static final int UNCLASSIFIED = FACES;
    private static final int GROUPS = FACES + 1;
    private static final int MAX_SCRATCH_BYTES = 4 * 1024 * 1024;
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private TerrainVertices() {}

    /** Adds what {@link #INPUT} reads besides vertex attributes. */
    static BindGroupLayout.Builder addTo(BindGroupLayout.Builder layout) {
        return layout.withUniform("TerrainVertexBuffer", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT);
    }

    /** The bytes a slot's base vertex counts in. */
    static int unit(ChunkSectionLayer layer) {
        return TEXEL;
    }

    /** The first vertex of a draw. */
    static int baseVertex(TerrainMesh.Slot slot) {
        return 0;
    }

    /** Writes where a layer's data starts into its instance, for layouts whose shaders look it up. */
    static void putSource(int[] instances, int offset, TerrainMesh.Slot slot) {
        instances[offset + 4] = slot.baseVertex();
        instances[offset + 5] = slot.baseVertex() + slot.indexCount() / 6 * (FACE / TEXEL);
    }

    static void bindInstances(RenderPass pass, GpuBufferSlice instances) {
        pass.setVertexBuffer(0, instances);
    }

    static void bindVertices(RenderPass pass, GpuBufferSlice vertices) {
        pass.setUniform("TerrainVertexBuffer", vertices);
    }

    private static final class Scratch {
        byte[] groups = new byte[0];
        byte[] faces = new byte[0];
        byte[] quadGroups = new byte[0];
        byte[] quadMarks = new byte[0];
        final int[] counts = new int[GROUPS];
        final int[] cursor = new int[GROUPS];

        void reserve(int count, int quads) {
            if (groups.length < count) {
                groups = new byte[Math.max(1, Integer.highestOneBit(count) * 2)];
            }
            if (quadGroups.length < quads) {
                quadGroups = new byte[Math.max(1, Integer.highestOneBit(quads) * 2)];
                quadMarks = new byte[quadGroups.length];
            }
        }

        void reserveFaces(int bytes) {
            if (faces.length < bytes) {
                faces = new byte[Integer.highestOneBit(bytes) * 2];
            }
        }
    }

    /**
     * Marks each axis-aligned quad's direction in the byte before its color (248 + direction; other quads 255), and
     * when {@code reorder} is set also sorts the faces by direction and returns the ranges. Translucent terrain is only
     * marked: its quads are sorted through an index buffer.
     */
    public static int[] group(MeshData mesh, boolean reorder) {
        return group(mesh, reorder, true);
    }

    /** Quads that face no axis are marked too, unless {@code slanted} is off; see {@link SlantedQuads}. */
    public static int[] group(MeshData mesh, boolean reorder, boolean slanted) {
        var state = mesh.drawState();
        if (state.primitiveTopology() != PrimitiveTopology.QUADS || reorder && mesh.indexBuffer() != null
                || state.vertexCount() < 4 || state.vertexCount() % 4 != 0) {
            return null;
        }
        int count = state.vertexCount() / 4;
        int bytes = count * FACE;
        var data = mesh.vertexBuffer().order(ByteOrder.nativeOrder());
        int quadBytes = data.remaining() - bytes;
        if (bytes > MAX_SCRATCH_BYTES || quadBytes < QUAD || quadBytes % QUAD != 0 || data.isReadOnly()) {
            return null;
        }
        int start = data.position();
        int quadStart = start + bytes;
        int quads = quadBytes / QUAD;
        var scratch = SCRATCH.get();
        scratch.reserve(count, quads);
        for (int quad = 0; quad < quads; quad++) {
            int at = quadStart + quad * QUAD;
            int group = classify(data, at);
            int mark = group < FACES ? DirectionalTerrain.NORMAL_ALPHA + group
                : slanted ? SlantedQuads.alpha(data, at, CORNER) : -1;
            scratch.quadGroups[quad] = (byte) group;
            scratch.quadMarks[quad] = (byte) mark; // -1 is 255.
            SpriteCorners.mark(data, at + PulledFormats.TERRAIN_BAKED_QUAD_VERTEX_UV_OFFSET, CORNER);
        }
        int[] counts = scratch.counts;
        Arrays.fill(counts, 0);
        int previous = -1;
        boolean alreadyGrouped = true;
        for (int face = 0; face < count; face++) {
            int at = start + face * FACE;
            int quad = data.getInt(at + PulledFormats.TERRAIN_FACE_BAKED_QUAD_INDEX_OFFSET);
            if (quad < 0 || quad >= quads) {
                return null;
            }
            data.put(at + MARK_OFFSET, scratch.quadMarks[quad]);
            int group = scratch.quadGroups[quad];
            if (group < FACES && !inside(data, at, quadStart + quad * QUAD, group / 2)) {
                group = UNCLASSIFIED;
            }
            scratch.groups[face] = (byte) group;
            counts[group]++;
            alreadyGrouped &= previous <= group;
            previous = group;
        }
        if (!reorder || counts[UNCLASSIFIED] == count) {
            return null;
        }

        int[] offsets = new int[GROUPS + 1];
        for (int group = 0; group < GROUPS; group++) {
            offsets[group + 1] = offsets[group] + counts[group];
        }
        if (!alreadyGrouped) {
            scratch.reserveFaces(bytes);
            int[] cursor = scratch.cursor;
            System.arraycopy(offsets, 0, cursor, 0, GROUPS);
            // Adjacent faces with the same normal can be copied in one contiguous transfer.
            for (int face = 0; face < count; ) {
                int group = scratch.groups[face];
                int end = face + 1;
                while (end < count && scratch.groups[end] == group) {
                    end++;
                }
                data.get(start + face * FACE, scratch.faces, cursor[group] * FACE, (end - face) * FACE);
                cursor[group] += end - face;
                face = end;
            }
            data.put(start, scratch.faces, 0, bytes);
        }
        return offsets;
    }

    /** Whether a face's plane is within the conservative section bounds that hidden sides are worked out from. */
    private static boolean inside(ByteBuffer data, int face, int quad, int axis) {
        float plane = ((data.getInt(face) >> axis * 8 & 255) - 7) / 15.0F + data.getFloat(quad + axis * Float.BYTES);
        return plane >= -1.0F && plane <= 17.0F;
    }

    /** The side an axis-aligned quad faces; any other is drawn from everywhere. */
    private static int classify(ByteBuffer data, int a) {
        int b = a + CORNER;
        int c = b + CORNER;
        int d = c + CORNER;
        for (int axis = 0; axis < 3; axis++) {
            int offset = axis * Float.BYTES;
            float plane = data.getFloat(a + offset);
            if (plane != data.getFloat(b + offset) || plane != data.getFloat(c + offset)
                    || plane != data.getFloat(d + offset)) {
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
