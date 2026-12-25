package dev.voidclient.amethyst;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.minecraft.world.phys.Vec3;

/** Groups axis-aligned quads once, when a section mesh is compiled. */
public final class DirectionalTerrain {
    /** The benchmark flag wins over the settings screen, which applies after a restart. */
    public static final boolean ENABLED = System.getProperty("amethyst.disableDirectionalTerrain") != null
        ? !Boolean.getBoolean("amethyst.disableDirectionalTerrain") : GraphicsProfiles.hiddenFaceCulling();
    private static final int FACES = 6;
    private static final int UNCLASSIFIED = FACES;
    private static final int GROUPS = FACES + 1;
    private static final int MAX_SCRATCH_BYTES = 4 * 1024 * 1024;
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private DirectionalTerrain() {}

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

    public record View(int positiveX, int negativeX, int positiveY, int negativeY, int positiveZ, int negativeZ) {
        public static View of(Vec3 camera) {
            return new View(positive(camera.x), negative(camera.x),
                positive(camera.y), negative(camera.y), positive(camera.z), negative(camera.z));
        }

        private static int positive(double coordinate) {
            return (int) Math.floor((coordinate + 1.0) / 16.0);
        }

        private static int negative(double coordinate) {
            return (int) Math.ceil((coordinate - 17.0) / 16.0);
        }

        int culledFaces(int x, int y, int z) {
            int mask = 0;
            if (x > positiveX) mask |= 1;
            if (x < negativeX) mask |= 2;
            if (y > positiveY) mask |= 4;
            if (y < negativeY) mask |= 8;
            if (z > positiveZ) mask |= 16;
            if (z < negativeZ) mask |= 32;
            return mask;
        }
    }

    /** The vertex color alpha of a quad facing direction {@code face}; shader pack programs read the normal from it. */
    public static final int NORMAL_ALPHA = 248;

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
            return null;
        }
        int stride = state.format().getVertexSize();
        int quads = state.vertexCount() / 4;
        int bytes = state.vertexCount() * stride;
        var vertices = mesh.vertexBuffer().order(ByteOrder.nativeOrder());
        if (bytes > MAX_SCRATCH_BYTES || bytes != vertices.remaining() || vertices.isReadOnly()) {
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
            int mark = group < FACES ? NORMAL_ALPHA + group
                : slanted ? SlantedQuads.alpha(vertices, start + quad * quadBytes + positionOffset, stride) : -1;
            if (colorOffset >= 0 && mark >= 0) {
                for (int vertex = 0; vertex < 4; vertex++) {
                    vertices.put(start + quad * quadBytes + vertex * stride + colorOffset, (byte) mark);
                }
            }
            if (uvOffset >= 0) {
                SpriteCorners.mark(vertices, start + quad * quadBytes + uvOffset, stride);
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
