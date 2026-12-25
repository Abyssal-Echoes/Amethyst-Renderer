package dev.voidclient.amethyst;

import java.util.Arrays;

/**
 * Finds the voxels of a unit that a straight line from outside can reach, so that the walls of caves nobody can see
 * into from afar are left out of its mesh. Never misses one the lines do reach: along its steepest axis a line moves
 * at most one voxel sideways per step, so every voxel it passes has another it passes among four in the next layer.
 * Following all of those at once, a whole row at a time, takes a fixed pass over the bits for each of 24 bundles
 * of directions.
 */
final class SightLines {
    private static final int UNIT = VoxelData.UNIT;
    private static final int LAYER = UNIT * 2;

    private long[] clear = new long[0];
    private long[] start;
    private long[] clearAcross;
    private long[] startAcross;
    private long[] reached;
    /** By face direction: the voxels from which a line leaves on that side. The last two along z, for faces along x. */
    private final long[][] seen = new long[6][];
    private final long[][] seenAcross = new long[6][];
    private int layers;

    /**
     * Works out {@link #from} for a unit of this many layers.
     *
     * @param hiding a bit for each voxel lines cannot pass, two longs per row along x
     * @param beside the voxels from which lines may start besides the open sky above the unit, laid out alike
     */
    void trace(long[] hiding, long[] beside, int layers) {
        this.layers = layers;
        int longs = layers * LAYER;
        if (clear.length < longs) {
            clear = new long[longs];
            start = new long[longs];
            clearAcross = new long[longs];
            startAcross = new long[longs];
            reached = new long[longs];
            for (int i = 0; i < 6; i++) {
                seen[i] = new long[longs];
                seenAcross[i] = new long[longs];
            }
        }
        for (int i = 0; i < 6; i++) {
            Arrays.fill(seen[i], 0, longs, 0);
            Arrays.fill(seenAcross[i], 0, longs, 0);
        }
        for (int i = 0; i < longs; i++) {
            clear[i] = ~hiding[i];
            start[i] = clear[i] & beside[i];
        }
        for (int layer = 0; layer < layers; layer++) {
            transpose(clear, clearAcross, layer * LAYER);
            transpose(start, startAcross, layer * LAYER);
        }
        for (int signs = 0; signs < 8; signs++) {
            int up = (signs & 1) == 0 ? 1 : -1;
            int row = (signs & 2) == 0 ? 1 : -1;
            boolean ahead = (signs & 4) == 0;
            steep(up, row, ahead);
            collect(seen, up, row > 0 ? 3 : 2, ahead ? 5 : 4);
            level(clear, start, up, row, ahead);
            collect(seen, up, row > 0 ? 3 : 2, ahead ? 5 : 4);
            level(clearAcross, startAcross, up, row, ahead);
            collect(seenAcross, up, row > 0 ? 5 : 4, ahead ? 3 : 2);
        }
        for (int direction = 0; direction < 6; direction++) {
            for (int layer = 0; layer < layers; layer++) {
                transpose(seenAcross[direction], reached, layer * LAYER);
            }
            for (int i = 0; i < longs; i++) seen[direction][i] |= reached[i];
        }
    }

    /** The voxels that lines leaving on this side pass, laid out as the rows given to {@link #trace}. */
    long[] from(int direction) {
        return seen[direction];
    }

    private void collect(long[][] into, int up, int second, int third) {
        long[] vertical = into[up > 0 ? 1 : 0];
        long[] one = into[second];
        long[] other = into[third];
        for (int i = 0, longs = layers * LAYER; i < longs; i++) {
            long bits = reached[i];
            if (bits == 0) continue;
            vertical[i] |= bits;
            one[i] |= bits;
            other[i] |= bits;
        }
    }

    /** Lines steeper than 45 degrees: each layer is reached from the one on the lines' outer side. */
    private void steep(int up, int row, boolean ahead) {
        for (int step = 0; step < layers; step++) {
            int layer = up > 0 ? layers - 1 - step : step;
            int base = layer * LAYER;
            if (step == 0) {
                System.arraycopy(up > 0 ? clear : start, base, reached, base, LAYER);
                continue;
            }
            int outer = base + up * LAYER;
            for (int z = 0; z < UNIT; z++) {
                int at = base + z * 2;
                long low = reached[outer + z * 2];
                long high = reached[outer + z * 2 + 1];
                int next = z + row;
                if (next >= 0 && next < UNIT) {
                    low |= reached[outer + next * 2];
                    high |= reached[outer + next * 2 + 1];
                }
                spread(clear, start, at, low, high, ahead);
            }
        }
    }

    /** Flatter lines along the rows' order: each row is reached from the next one of its layer and the layer beyond. */
    private void level(long[] clear, long[] start, int up, int row, boolean ahead) {
        for (int step = 0; step < layers; step++) {
            int layer = up > 0 ? layers - 1 - step : step;
            int base = layer * LAYER;
            if (step == 0 && up > 0) {
                // Open sky lies beyond the highest layer.
                System.arraycopy(clear, base, reached, base, LAYER);
                continue;
            }
            int outer = step == 0 ? -1 : base + up * LAYER;
            for (int i = 0; i < UNIT; i++) {
                int z = row > 0 ? UNIT - 1 - i : i;
                int at = base + z * 2;
                long low = 0;
                long high = 0;
                if (i > 0) {
                    int next = (z + row) * 2;
                    low = reached[base + next];
                    high = reached[base + next + 1];
                    if (outer >= 0) {
                        low |= reached[outer + next];
                        high |= reached[outer + next + 1];
                    }
                }
                spread(clear, start, at, low, high, ahead);
            }
        }
    }

    private void spread(long[] clear, long[] start, int at, long low, long high, boolean ahead) {
        if ((low | high) != 0) {
            if (ahead) {
                low |= low >>> 1 | high << 63;
                high |= high >>> 1;
            } else {
                high |= high << 1 | low >>> 63;
                low |= low << 1;
            }
        }
        reached[at] = low & clear[at] | start[at];
        reached[at + 1] = high & clear[at + 1] | start[at + 1];
    }

    /** Swaps x and z of one layer. */
    private void transpose(long[] from, long[] to, int base) {
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 2; x++) {
                boolean any = false;
                for (int i = 0; i < 64; i++) {
                    block[i] = from[base + (z * 64 + i) * 2 + x];
                    any |= block[i] != 0;
                }
                if (any) transpose(block);
                for (int i = 0; i < 64; i++) {
                    to[base + (x * 64 + i) * 2 + z] = block[i];
                }
            }
        }
    }

    private final long[] block = new long[64];

    private static void transpose(long[] bits) {
        long mask = 0x00000000FFFFFFFFL;
        for (int width = 32; width != 0; width >>= 1, mask ^= mask << width) {
            for (int i = 0; i < 64; i = (i + width + 1) & ~width) {
                long swap = (bits[i] >>> width ^ bits[i + width]) & mask;
                bits[i] ^= swap << width;
                bits[i + width] ^= swap;
            }
        }
    }
}
