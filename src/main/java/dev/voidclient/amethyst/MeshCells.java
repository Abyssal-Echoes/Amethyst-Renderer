package dev.voidclient.amethyst;

import java.util.Arrays;

/**
 * Sorts the solid faces of a finished mesh into squares of its unit, so that the squares outside the view or behind a
 * hill can be left out one by one. Units are large, and one tree in sight made the graphics card go through all of
 * their faces. Faces that reach into more than one square come first and are drawn with any of them.
 */
final class MeshCells {
    /** Squares along one side of a unit. */
    static final int SIDE = 8;
    static final int COUNT = SIDE * SIDE;
    static final long ALL = -1L;
    /** A draw of its own costs about as much as this many faces that turn out not to be seen. */
    static final int GAP = 128;
    private static final int GROUPS = COUNT + 1;
    private static final int WIDTH = VoxelData.UNIT / SIDE;

    /** The mesh's faces in their new order, until they are uploaded. */
    int[] quads;
    /** The heights of the downward and upward faces, the only part of the faces needed after that. */
    private final int[] planes;
    /** Where each group of each direction starts: the faces of several squares, then those of each square. */
    private final int[] starts = new int[6 * GROUPS + 1];
    /** The squares with faces of their own in each direction, one bit each. */
    private final long[] filled = new long[6];
    /** The heights each square's faces reach, in blocks above the world's floor. */
    final int[] low = new int[COUNT];
    final int[] high = new int[COUNT];
    /**
     * For the camera height {@link #sortedFor}: where the downward and upward faces of each group end that may be
     * turned toward it. They lie sorted by height, so the tops of land above the eye are left out exactly.
     */
    private final int[] ends = new int[2 * GROUPS];
    private int sortedFor = Integer.MIN_VALUE;
    private final int level;

    MeshCells(LodMesher.Mesh mesh, int level) {
        this.level = level;
        var from = mesh.quads();
        quads = new int[from.length];
        Arrays.fill(low, Integer.MAX_VALUE);
        Arrays.fill(high, Integer.MIN_VALUE);
        int solid = mesh.starts()[6];
        var groups = new byte[solid];
        for (int direction = 0; direction < 6; direction++) {
            int first = mesh.starts()[direction], end = mesh.starts()[direction + 1];
            var counts = new int[GROUPS];
            for (int i = first; i < end; i++) counts[groups[i] = (byte) (measure(from, i * LodMesher.QUAD_INTS, level) + 1)]++;
            for (int cell = 0; cell < COUNT; cell++) if (counts[cell + 1] != 0) filled[direction] |= 1L << cell;
            int at = first;
            for (int group = 0; group < GROUPS; group++) {
                starts[direction * GROUPS + group] = at;
                int count = counts[group];
                counts[group] = at;
                at += count;
            }
            var order = direction < 2 ? byHeight(from, first, end, direction == 0, level) : null;
            for (int i = first; i < end; i++) {
                int face = order == null ? i : order[i - first];
                System.arraycopy(from, face * LodMesher.QUAD_INTS, quads, counts[groups[face]]++ * LodMesher.QUAD_INTS,
                    LodMesher.QUAD_INTS);
            }
        }
        starts[6 * GROUPS] = solid;
        // See-through faces blend in the order they were made.
        System.arraycopy(from, solid * LodMesher.QUAD_INTS, quads, solid * LodMesher.QUAD_INTS,
            from.length - solid * LodMesher.QUAD_INTS);
        planes = new int[mesh.starts()[2]];
        for (int i = 0; i < planes.length; i++) planes[i] = plane(quads, i, level);
    }

    /** Hands over the faces to upload. Kept, those of the whole horizon took hundreds of megabytes. */
    int[] takeQuads() {
        var taken = quads;
        quads = null;
        return taken;
    }

    /** The height of a downward or upward face, in blocks above the world's floor. Slopes may be seen from below. */
    private static int plane(int[] quads, int face, int level) {
        int a = quads[face * LodMesher.QUAD_INTS];
        if (quads[face * LodMesher.QUAD_INTS + 1] < 0) return 0;
        int y = a >>> 7 & 511 | (quads[face * LodMesher.QUAD_INTS + 2] >>> 14 & 7) << 9;
        return y + (a >>> 23 & 1) << level;
    }

    /** The faces from {@code first} to {@code end} from the lowest to the highest, or the other way around. */
    private static int[] byHeight(int[] quads, int first, int end, boolean down, int level) {
        var keys = new long[end - first];
        for (int i = 0; i < keys.length; i++) {
            int height = plane(quads, first + i, level);
            keys[i] = (long) (down ? -height : height) << 32 | i;
        }
        Arrays.sort(keys);
        var order = new int[keys.length];
        for (int i = 0; i < order.length; i++) order[i] = first + (int) keys[i];
        return order;
    }

    /** Finds {@link #ends} for a camera at most a block away from this height. */
    private void sortFor(int height) {
        sortedFor = height;
        for (int direction = 0; direction < 2; direction++) {
            for (int group = 0; group < GROUPS; group++) {
                int low = starts[direction * GROUPS + group], high = starts[direction * GROUPS + group + 1];
                while (low < high) {
                    int middle = low + high >>> 1;
                    int plane = planes[middle];
                    if (direction == 0 ? plane > height - 1 : plane < height + 2) low = middle + 1;
                    else high = middle;
                }
                ends[direction * GROUPS + group] = low;
            }
        }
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
    int ranges(double x, double y, double z, double size, int faces, long shown, int[] out) {
        double cell = size / SIDE;
        int length = 0, end = -1;
        if (sortedFor != (int) Math.floor(y)) sortFor((int) Math.floor(y));
        for (int direction = 0; direction < 6; direction++) {
            if ((faces & 1 << direction) == 0) continue;
            long left = shown & filled[direction] & facing(direction, x, z, cell);
            for (int group = 0; ; ) {
                int first = starts[direction * GROUPS + group], next = direction < 2 ? ends[direction * GROUPS + group]
                    : starts[direction * GROUPS + group + 1];
                if (first < next) {
                    if (end >= 0 && first - end <= GAP) {
                        out[length - 1] = next - out[length - 2];
                    } else {
                        out[length++] = first;
                        out[length++] = next - first;
                    }
                    end = next;
                }
                if (left == 0) break;
                group = Long.numberOfTrailingZeros(left) + 1;
                left &= left - 1;
            }
        }
        return length;
    }

    static final int ROOM = 2 * 6 * GROUPS;

    /** The squares whose faces in one direction may be turned toward the camera; heights are left to {@link #ends}. */
    private static long facing(int direction, double x, double z, double cell) {
        long squares = 0;
        switch (direction) {
            case 2, 3 -> {
                for (int row = 0; row < SIDE; row++) {
                    if (direction == 2 ? z + (row + 1) * cell > 0 : z + row * cell < 0) squares |= ROW << row * SIDE;
                }
            }
            case 4, 5 -> {
                for (int column = 0; column < SIDE; column++) {
                    if (direction == 4 ? x + (column + 1) * cell > 0 : x + column * cell < 0) squares |= COLUMN << column;
                }
            }
            default -> squares = ALL;
        }
        return squares;
    }

    private static final long ROW = 0xffL, COLUMN = 0x0101010101010101L;
}
