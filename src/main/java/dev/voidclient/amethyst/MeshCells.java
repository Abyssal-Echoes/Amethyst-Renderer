package dev.voidclient.amethyst;

import java.util.Arrays;

/**
 * Sorts the solid faces of a finished mesh into squares of its unit, so that the squares outside the view or behind a
 * hill can be left out one by one. Units are large, and one tree in sight made the graphics card go through all of
 * their faces. Faces that reach into more than one square come first and are drawn with any of them.
 */
final class MeshCells {
    /** Squares along one side of a unit. */
    static final int SIDE = 4;
    static final int COUNT = SIDE * SIDE;
    static final int ALL = (1 << COUNT) - 1;
    /** A draw of its own costs about as much as this many faces that turn out not to be seen. */
    static final int GAP = 256;
    private static final int GROUPS = COUNT + 1;
    private static final int WIDTH = VoxelData.UNIT / SIDE;

    /** The mesh's faces in their new order. */
    final int[] quads;
    /** Where each group of each direction starts: the faces of several squares, then those of each square. */
    private final int[] starts = new int[6 * GROUPS + 1];
    /** The heights each square's faces reach, in blocks above the world's floor. */
    final int[] low = new int[COUNT];
    final int[] high = new int[COUNT];
    /** The highest downward face of each square: from above it, none of them shows. */
    private final int[] ceiling = new int[COUNT];

    MeshCells(LodMesher.Mesh mesh, int level) {
        var from = mesh.quads();
        quads = new int[from.length];
        Arrays.fill(low, Integer.MAX_VALUE);
        Arrays.fill(high, Integer.MIN_VALUE);
        Arrays.fill(ceiling, Integer.MIN_VALUE);
        int solid = mesh.starts()[6];
        var groups = new byte[solid];
        for (int direction = 0; direction < 6; direction++) {
            int first = mesh.starts()[direction], end = mesh.starts()[direction + 1];
            var counts = new int[GROUPS];
            for (int i = first; i < end; i++) counts[groups[i] = (byte) (measure(from, i * LodMesher.QUAD_INTS, level) + 1)]++;
            int at = first;
            for (int group = 0; group < GROUPS; group++) {
                starts[direction * GROUPS + group] = at;
                int count = counts[group];
                counts[group] = at;
                at += count;
            }
            for (int i = first; i < end; i++) {
                System.arraycopy(from, i * LodMesher.QUAD_INTS, quads, counts[groups[i]]++ * LodMesher.QUAD_INTS,
                    LodMesher.QUAD_INTS);
            }
        }
        starts[6 * GROUPS] = solid;
        // See-through faces blend in the order they were made.
        System.arraycopy(from, solid * LodMesher.QUAD_INTS, quads, solid * LodMesher.QUAD_INTS,
            from.length - solid * LodMesher.QUAD_INTS);
    }

    /** The square a face lies in, or -1 for several. Raises or lowers the heights of all it touches. */
    private int measure(int[] quads, int at, int level) {
        int a = quads[at], b = quads[at + 1], c = quads[at + 2];
        int x = a & 127, z = a >>> 16 & 127, y = a >>> 7 & 511;
        int direction = a >>> 23 & 7;
        int endX, endZ, bottom, top;
        if (b < 0) {
            // The far height grid: positions and widths in chunks, heights in blocks.
            int size = 1 << (b >>> 9 & 7);
            endX = (x + size << 4) - 1 >> level;
            endZ = (z + size << 4) - 1 >> level;
            x = x << 4 >> level;
            z = z << 4 >> level;
            int second = c >>> 14 & 511, third = c >>> 23 & 511, fourth = b & 511;
            bottom = Math.min(Math.min(y, second), Math.min(third, fourth));
            top = Math.max(Math.max(y, second), Math.max(third, fourth)) + 1;
        } else {
            y |= (c >>> 14 & 7) << 9;
            int first = b & 127, second = b >>> 7 & 511;
            endX = direction < 4 ? x + first : x;
            endZ = direction < 2 ? z + second : direction < 4 ? z : z + first;
            bottom = y << level;
            top = y + 1 + (direction < 2 ? 0 : second) << level;
        }
        int firstX = x / WIDTH, firstZ = z / WIDTH;
        int lastX = Math.min(SIDE - 1, endX / WIDTH), lastZ = Math.min(SIDE - 1, endZ / WIDTH);
        if (firstX != lastX || firstZ != lastZ) return -1;
        int cell = firstZ * SIDE + firstX;
        low[cell] = Math.min(low[cell], bottom);
        high[cell] = Math.max(high[cell], top);
        if (direction == 0) ceiling[cell] = Math.max(ceiling[cell], top);
        return cell;
    }

    /**
     * Lists the faces to draw as pairs of a first face and a count, joining those with few others between them.
     *
     * @param x where the unit's corner is seen from the camera, as {@code z}
     * @param y the camera's height above the world's floor
     * @param faces the directions that may be seen of the unit as a whole, one bit each
     * @param shown the squares to draw, one bit each
     * @return how many numbers of {@code out} are used, which has room for {@link #ROOM}
     */
    int ranges(double x, double y, double z, double size, int faces, int shown, int[] out) {
        double cell = size / SIDE;
        int length = 0, end = -1;
        for (int direction = 0; direction < 6; direction++) {
            if ((faces & 1 << direction) == 0) continue;
            for (int group = 0; group < GROUPS; group++) {
                int first = starts[direction * GROUPS + group], next = starts[direction * GROUPS + group + 1];
                if (first == next || group > 0 && ((shown & 1 << group - 1) == 0
                        || !faces(direction, group - 1, x, y, z, cell))) continue;
                if (end >= 0 && first - end <= GAP) {
                    out[length - 1] = next - out[length - 2];
                } else {
                    out[length++] = first;
                    out[length++] = next - first;
                }
                end = next;
            }
        }
        return length;
    }

    static final int ROOM = 2 * 6 * GROUPS;

    /** Whether the faces of a square in one direction may be turned toward the camera. */
    private boolean faces(int direction, int square, double x, double y, double z, double cell) {
        return switch (direction) {
            case 0 -> y < ceiling[square];
            case 2 -> z + (square / SIDE + 1) * cell > 0;
            case 3 -> z + square / SIDE * cell < 0;
            case 4 -> x + (square % SIDE + 1) * cell > 0;
            case 5 -> x + square % SIDE * cell < 0;
            default -> true;
        };
    }
}
