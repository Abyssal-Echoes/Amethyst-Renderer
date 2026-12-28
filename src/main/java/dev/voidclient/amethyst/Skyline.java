package dev.voidclient.amethyst;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * How high the ground stands in every direction around the camera, so that distant units wholly behind nearer hills
 * are not drawn. Terrain goes in from the nearest to the farthest, each unit asked about before its own is added.
 * Every rounding is toward the ground hiding less: a unit is left out only when no point of it could be seen.
 */
final class Skyline {
    /** Cells along one side of a unit. */
    static final int SIDE = 16;
    /** Ground so low that it hides nothing, and a top that needs no drawing. */
    static final float NONE = -1.0e9F;
    private static final int QUARTER = 1024;
    private static final int BINS = QUARTER * 4;

    /**
     * The shape of a unit in {@link #SIDE} squared cells, in world heights: up to where the ground is solid all over
     * the cell, and the top of the highest thing in it.
     */
    record Relief(float[] ground, float[] top) {}

    /**
     * Reads a finished mesh. The heights of its upward faces are those of the ground where the mesh shows the shape of
     * unexplored land; where it shows chunks, caves may lie below them, and {@code known} tells up to where there are none.
     *
     * @param hidden the chunks the mesh leaves to the game
     * @param shaped whether the shape of the land fills in for the chunks that are not known
     */
    static Relief relief(LodMesher.Mesh mesh, LodMesher.Ground known, BitSet hidden, boolean shaped,
            int level, int minY) {
        var ground = new float[SIDE * SIDE];
        var top = new float[ground.length];
        Arrays.fill(ground, Float.MAX_VALUE);
        Arrays.fill(top, NONE);
        int width = VoxelData.UNIT / SIDE;
        var quads = mesh.quads();
        for (int i = 0; i < quads.length; i += LodMesher.QUAD_INTS) {
            int a = quads[i], b = quads[i + 1];
            int x = a & 127, z = a >>> 16 & 127, y = a >>> 7 & 511;
            int direction = a >>> 23 & 7;
            int endX, endZ;
            float low, high;
            boolean level0 = true;
            if (b < 0) {
                // The far height grid: positions and widths in chunks, heights in blocks.
                level0 = (b >>> 12 & 7) == 0;
                int c = quads[i + 2];
                int size = 1 << (b >>> 9 & 7);
                int scale = 16 >> level;
                if (scale == 0) scale = 1;
                endX = (x + size) * scale;
                endZ = (z + size) * scale;
                x *= scale;
                z *= scale;
                int second = c >>> 14 & 511, third = c >>> 23 & 511, fourth = b & 511;
                low = minY + Math.min(Math.min(y, second), Math.min(third, fourth));
                high = minY + Math.max(Math.max(y, second), Math.max(third, fourth)) + 1;
            } else {
                y |= quads[i + 2] >>> 14 << 9;
                int first = (b & 127) + 1, second = (b >>> 7 & 511) + 1;
                endX = direction < 4 ? x + first : x + 1;
                endZ = direction < 2 ? z + second : direction < 4 ? z + 1 : z + first;
                high = minY + (direction < 2 ? y + direction : y + second) * (1 << level);
                low = high;
                level0 = direction == 1;
            }
            for (int v = z / width; v <= (endZ - 1) / width; v++) {
                for (int u = x / width; u <= (endX - 1) / width; u++) {
                    int cell = v * SIDE + u;
                    top[cell] = Math.max(top[cell], high);
                    if (level0) ground[cell] = Math.min(ground[cell], low);
                }
            }
        }
        for (int i = 0; i < ground.length; i++) {
            if (known != null) {
                ground[i] = shaped ? Math.min(ground[i], known.heights()[i])
                    : known.missing()[i] ? NONE : known.heights()[i];
            }
            if (ground[i] == Float.MAX_VALUE || known == null && !shaped) ground[i] = NONE;
        }
        int chunks = VoxelData.UNIT << level >> 4;
        for (int i = hidden.nextSetBit(0); i >= 0; i = hidden.nextSetBit(i + 1)) {
            // A cell is a chunk or smaller up to level 1, and holds several chunks above.
            int x = (i % chunks << 4 >> level) / width, z = (i / chunks << 4 >> level) / width;
            int cells = Math.max(1, (16 >> level) / width);
            for (int v = 0; v < cells; v++) Arrays.fill(ground, (z + v) * SIDE + x, (z + v) * SIDE + x + cells, NONE);
        }
        return new Relief(ground, top);
    }

    /** By direction, the steepest slope from the camera that still runs into the ground. */
    private final float[] slopes = new float[BINS];
    private double cameraX;
    private double cameraY;
    private double cameraZ;
    /** How far from there the camera may move with the answers still right. */
    private double slack;
    private int from;
    private int to;
    private double nearest;
    private double farthest;

    void begin(double x, double y, double z, double slack) {
        cameraX = x;
        cameraY = y;
        cameraZ = z;
        this.slack = slack;
        Arrays.fill(slopes, NONE);
    }

    /** An angle that grows as the direction turns, from 0 to 4 for a full turn: enough to tell directions apart. */
    private static double turn(double x, double z) {
        double along = x / (Math.abs(x) + Math.abs(z));
        return z >= 0 ? 1.0 - along : 3.0 + along;
    }

    /**
     * The directions and distances of a rectangle; false when the camera may be over it.
     *
     * @param within only directions that hit it wherever the camera is, instead of any that may
     */
    private boolean measure(double minX, double minZ, double sizeX, double sizeZ, boolean within) {
        double grow = within ? 0.0 : slack;
        double x0 = minX - cameraX - grow;
        double z0 = minZ - cameraZ - grow;
        double x1 = minX + sizeX - cameraX + grow;
        double z1 = minZ + sizeZ - cameraZ + grow;
        double nearX = Math.max(0.0, Math.max(x0, -x1));
        double nearZ = Math.max(0.0, Math.max(z0, -z1));
        if (nearX <= slack && nearZ <= slack) return false;
        double farX = Math.max(-x0, x1);
        double farZ = Math.max(-z0, z1);
        nearest = Math.sqrt(nearX * nearX + nearZ * nearZ);
        farthest = Math.sqrt(farX * farX + farZ * farZ);
        // The corners seen farthest to the left and to the right.
        double startX, startZ, endX, endZ;
        if (z0 > 0) {
            startX = x1; startZ = x1 > 0 ? z0 : z1; endX = x0; endZ = x0 < 0 ? z0 : z1;
        } else if (z1 < 0) {
            startX = x0; startZ = x0 < 0 ? z1 : z0; endX = x1; endZ = x1 > 0 ? z1 : z0;
        } else if (x0 > 0) {
            startX = x0; startZ = z0; endX = x0; endZ = z1;
        } else {
            startX = x1; startZ = z1; endX = x1; endZ = z0;
        }
        double start = turn(startX, startZ) * QUARTER;
        double end = turn(endX, endZ) * QUARTER;
        if (end < start) end += BINS;
        if (within) {
            // A camera that moved sees the square's sides turned by up to this much.
            double turned = slack / Math.max(1.0, nearest) * QUARTER * 1.5;
            from = (int) Math.ceil(start + turned);
            to = (int) Math.floor(end - turned);
        } else {
            from = (int) Math.floor(start);
            to = (int) Math.ceil(end);
        }
        return true;
    }

    /** Whether anything of a unit may be seen over the ground added so far. */
    boolean shows(double minX, double minZ, double size, Relief relief, float highest) {
        if (!measure(minX, minZ, size, size, false)) return true;
        // Most units show at their highest point, and most hidden ones hide it as well.
        if (!over(highest)) return false;
        return relief == null || shows(minX, minZ, size, relief, 0, 0, SIDE);
    }

    /** Whether anything of a square of a unit's cells may be seen. */
    private boolean shows(double minX, double minZ, double size, Relief relief, int fromX, int fromZ, int side) {
        double cell = size / SIDE;
        for (int z = fromZ; z < fromZ + side; z++) {
            for (int x = fromX; x < fromX + side; x++) {
                float top = relief.top[z * SIDE + x];
                if (top == NONE) continue;
                if (!measure(minX + x * cell, minZ + z * cell, cell, cell, false) || over(top)) return true;
            }
        }
        return false;
    }

    private boolean over(float top) {
        double rise = top - cameraY + slack;
        float slope = (float) (rise / (rise > 0 ? nearest : farthest));
        for (int i = from; i < to; i++) {
            if (slopes[i & BINS - 1] < slope) return true;
        }
        return false;
    }

    /**
     * Adds a unit's ground, which hides what is asked about from now on. Cells go in with a neighbour across the line
     * of sight as well: a direction along the border between two is not wholly inside either.
     */
    void add(double minX, double minZ, double size, Relief relief) {
        if (relief != null) add(minX, minZ, size, relief, 0, 0, SIDE);
    }

    private void add(double minX, double minZ, double size, Relief relief, int fromX, int fromZ, int side) {
        double cell = size / SIDE;
        boolean alongX = Math.abs(minX + size / 2 - cameraX) > Math.abs(minZ + size / 2 - cameraZ);
        var ground = relief.ground;
        for (int z = fromZ; z < fromZ + side; z++) {
            for (int x = fromX; x < fromX + side; x++) {
                float height = ground[z * SIDE + x];
                if (height == NONE) continue;
                boolean inside = alongX ? z + 1 < fromZ + side : x + 1 < fromX + side;
                float both = inside ? Math.min(height, ground[alongX ? (z + 1) * SIDE + x : z * SIDE + x + 1]) : NONE;
                double cellX = minX + x * cell, cellZ = minZ + z * cell;
                if (both != NONE) raise(cellX, cellZ, alongX ? cell : cell * 2, alongX ? cell * 2 : cell, both);
                if (height > both) raise(cellX, cellZ, cell, cell, height);
            }
        }
    }

    private void raise(double minX, double minZ, double sizeX, double sizeZ, float ground) {
        if (!measure(minX, minZ, sizeX, sizeZ, true)) return;
        double rise = ground - cameraY - slack;
        float slope = (float) (rise / (rise > 0 ? farthest + slack : Math.max(1.0, nearest - slack)));
        for (int i = from; i < to; i++) {
            if (slopes[i & BINS - 1] < slope) slopes[i & BINS - 1] = slope;
        }
    }

    /** A unit to ask about; one that only stands in the way of others is not drawn in full yet, and hides nothing. */
    record Entry(VoxelLod.Key key, Relief relief, float highest, boolean whole) {}

    /**
     * The units with parts out of sight behind others of the list or their own ground, for any camera within the slack
     * given to {@link #begin}, and which of their {@link MeshCells} those are.
     */
    Map<VoxelLod.Key, Long> hidden(List<Entry> entries) {
        var units = new HashMap<VoxelLod.Key, Entry>(entries.size() * 2);
        var roots = new HashSet<VoxelLod.Key>();
        for (var entry : entries) {
            units.put(entry.key, entry);
            var key = entry.key;
            while (key.level() < VoxelData.LEVELS - 1) key = key.parent();
            roots.add(key);
        }
        // From the nearest outward: squares of a grid and their quarters never stand in front of ones asked before them.
        int size = VoxelData.UNIT << VoxelData.LEVELS - 1;
        int x = (int) Math.floor(cameraX / size), z = (int) Math.floor(cameraZ / size);
        var order = new ArrayList<>(roots);
        order.sort(Comparator.comparingInt(key -> Math.abs(key.x() - x) + Math.abs(key.z() - z)));
        var hidden = new HashMap<VoxelLod.Key, Long>();
        for (var root : order) ask(root, units, hidden);
        return hidden;
    }

    private void ask(VoxelLod.Key key, HashMap<VoxelLod.Key, Entry> units, Map<VoxelLod.Key, Long> hidden) {
        double size = key.size();
        var entry = units.get(key);
        if (entry != null) {
            // What cannot be seen itself hides nothing more either.
            double minX = key.x() * size, minZ = key.z() * size;
            if (!shows(minX, minZ, size, entry.relief, entry.highest)) {
                hidden.put(key, MeshCells.ALL);
            } else if (entry.relief != null) {
                long squares = askSquares(minX, minZ, size, entry, 0, 0, SIDE);
                if (squares != 0) hidden.put(key, squares);
                // Once more as one, for the directions along the borders of its squares.
                if (entry.whole) add(minX, minZ, size, entry.relief);
            }
            return;
        }
        if (key.level() == 0) return;
        int first = (cameraX >= (key.x() + 0.5) * size ? 1 : 0) | (cameraZ >= (key.z() + 0.5) * size ? 2 : 0);
        for (int turned = 0; turned < 4; turned++) {
            int i = first ^ turned;
            ask(new VoxelLod.Key(key.level() - 1, key.x() * 2 + (i & 1), key.z() * 2 + (i >> 1)), units, hidden);
        }
    }

    /** Asks about the squares of a unit that shows, from the nearest outward as well; returns the ones that do not. */
    private long askSquares(double minX, double minZ, double size, Entry entry, int fromX, int fromZ, int side) {
        if (side > SIDE / MeshCells.SIDE) {
            int half = side / 2;
            long squares = 0;
            int first = (cameraX >= minX + (fromX + half) * size / SIDE ? 1 : 0)
                | (cameraZ >= minZ + (fromZ + half) * size / SIDE ? 2 : 0);
            for (int turned = 0; turned < 4; turned++) {
                int i = first ^ turned;
                squares |= askSquares(minX, minZ, size, entry, fromX + (i & 1) * half, fromZ + (i >> 1) * half, half);
            }
            return squares;
        }
        if (!shows(minX, minZ, size, entry.relief, fromX, fromZ, side)) {
            return 1L << fromZ / side * MeshCells.SIDE + fromX / side;
        }
        if (entry.whole) add(minX, minZ, size, entry.relief, fromX, fromZ, side);
        return 0;
    }
}
