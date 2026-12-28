package dev.voidclient.amethyst;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.jpountz.lz4.LZ4Factory;

/**
 * The voxel format of the distant terrain. A voxel is one int: a block state id in the top 16 bits, a biome
 * index in the next 8, then block light and sky light in 4 bits each. Light is kept for every voxel that light
 * can reach: air, plants, water. State 0 is air, and {@link #FILL_STATE} stands for solid ground that cannot
 * be seen, which keeps the stored data small.
 *
 * <p>Level {@code L} has voxels of {@code 2^L} blocks. A tile is {@link #TILE} voxels square and the full
 * world height tall. A unit, the piece that is meshed and drawn, is {@link #UNIT_TILES} tiles square.
 */
final class VoxelData {
    static final int TILE = 32;
    static final int UNIT_TILES = 4;
    static final int UNIT = TILE * UNIT_TILES;
    static final int LEVELS = 5;
    static final int FILL_STATE = 0xFFFF;
    static final int FILL = FILL_STATE << 16;
    /** Part of the store's folder name, so data in an older layout is never read. */
    static final int FORMAT = 3;

    /** How much a state hides what is behind it: 3 opaque, 2 partly see-through, 1 plants, 0 air. */
    interface Opacity {
        int of(int state);
    }

    static volatile Opacity opacity = state -> state == 0 ? 0 : 3;

    private static final LZ4Factory LZ4 = LZ4Factory.fastestInstance();

    private VoxelData() {}

    static int value(int state, int biome, int block, int sky) {
        return state << 16 | (biome & 255) << 8 | (block & 15) << 4 | sky & 15;
    }

    static int state(int voxel) {
        return voxel >>> 16;
    }

    static int biome(int voxel) {
        return voxel >>> 8 & 255;
    }

    static int block(int voxel) {
        return voxel >>> 4 & 15;
    }

    static int sky(int voxel) {
        return voxel & 15;
    }

    /** Block light in the high four bits, sky light in the low four. */
    static int light(int voxel) {
        return voxel & 255;
    }

    /** Whether the voxel holds anything other than air. */
    static boolean solid(int voxel) {
        return voxel >>> 16 != 0;
    }

    /** Voxels in one column of a tile at this level, for a world this many blocks tall. */
    static int height(int worldHeight, int level) {
        return Math.max(1, worldHeight >> level);
    }

    static int tileVolume(int worldHeight, int level) {
        return TILE * TILE * height(worldHeight, level);
    }

    static int index(int x, int y, int z) {
        return (y * TILE + z) * TILE + x;
    }

    /**
     * Memory of one thread that is used again. Coding tiles was a quarter of everything allocated while land is read
     * in, and the pauses to clean that up showed as stutter.
     */
    private static final class Scratch {
        final Int2IntOpenHashMap palette = new Int2IntOpenHashMap();
        int[] values = new int[256];
        byte[] raw = new byte[0];
        byte[] packed = new byte[0];
        private short[] indexes = new short[0];

        Scratch() {
            palette.defaultReturnValue(-1);
        }

        short[] indexes(int length) {
            if (indexes.length < length) indexes = new short[length];
            return indexes;
        }

        byte[] raw(int length) {
            if (raw.length < length) raw = new byte[length];
            return raw;
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Palette, then indexes compressed with LZ4. A tile of one value is stored as just that value. */
    static byte[] encode(int[] voxels) {
        var scratch = SCRATCH.get();
        var palette = scratch.palette;
        palette.clear();
        var values = scratch.values;
        var indexes = scratch.indexes(voxels.length);
        int size = 0;
        int last = voxels.length == 0 ? 0 : voxels[0] + 1;
        int index = 0;
        for (int i = 0; i < voxels.length; i++) {
            int voxel = voxels[i];
            // Neighboring voxels are usually equal, which skips most of the lookups.
            if (voxel != last) {
                last = voxel;
                index = palette.putIfAbsent(voxel, size);
                if (index < 0) {
                    if (size == 65536) {
                        throw new IllegalStateException("Too many voxel values in one tile");
                    }
                    index = size;
                    if (size == values.length) values = scratch.values = Arrays.copyOf(values, size * 2);
                    values[size++] = voxel;
                }
            }
            indexes[i] = (short) index;
        }
        if (size == 1) {
            return ByteBuffer.allocate(9).put((byte) 0).putInt(voxels.length).putInt(values[0]).array();
        }
        boolean wide = size > 256;
        int rawLength = voxels.length * (wide ? 2 : 1);
        var raw = scratch.raw(rawLength);
        if (wide) {
            for (int i = 0; i < voxels.length; i++) {
                raw[2 * i] = (byte) indexes[i];
                raw[2 * i + 1] = (byte) (indexes[i] >> 8);
            }
        } else {
            for (int i = 0; i < voxels.length; i++) raw[i] = (byte) indexes[i];
        }
        var compressor = LZ4.fastCompressor();
        int most = compressor.maxCompressedLength(rawLength);
        if (scratch.packed.length < most) scratch.packed = new byte[most];
        var packed = scratch.packed;
        int packedLength = compressor.compress(raw, 0, rawLength, packed, 0, most);
        var out = ByteBuffer.allocate(1 + 4 + 4 + 4 * size + 4 + packedLength);
        out.put((byte) (wide ? 2 : 1)).putInt(voxels.length).putInt(size);
        for (int i = 0; i < size; i++) {
            out.putInt(values[i]);
        }
        out.putInt(packedLength).put(packed, 0, packedLength);
        return out.array();
    }

    static int[] decode(byte[] data) {
        return decode(data, null);
    }

    /** Decodes into {@code target} when it has the right length. */
    static int[] decode(byte[] data, int[] target) {
        var in = ByteBuffer.wrap(data);
        int type = in.get();
        int count = in.getInt();
        var voxels = target != null && target.length == count ? target : new int[count];
        if (type == 0) {
            Arrays.fill(voxels, in.getInt());
            return voxels;
        }
        int size = in.getInt();
        var values = new int[size];
        for (int i = 0; i < size; i++) {
            values[i] = in.getInt();
        }
        int packedLength = in.getInt();
        boolean wide = type == 2;
        int rawLength = count * (wide ? 2 : 1);
        var raw = SCRATCH.get().raw(rawLength);
        LZ4.fastDecompressor().decompress(data, in.position(), raw, 0, rawLength);
        if (wide) {
            for (int i = 0; i < count; i++) {
                voxels[i] = values[(raw[2 * i] & 0xff) | (raw[2 * i + 1] & 0xff) << 8];
            }
        } else {
            for (int i = 0; i < count; i++) {
                voxels[i] = values[raw[i] & 0xff];
            }
        }
        return voxels;
    }

    /**
     * Fills one quarter of a parent tile from a child tile at the level below. Of a parent's eight children,
     * the most opaque wins, except that a canopy covering at least half the upper layer beats the ground below.
     * Among equals the upper layer wins,
     * and then the value seen most often. Fill loses to real blocks. A parent is air only when all eight
     * children are, with the brightest of their light.
     */
    static void downsample(int[] child, int childHeight, int[] parent, int parentHeight, int quarterX, int quarterZ) {
        int half = TILE / 2;
        var candidates = new int[8];
        var scores = new int[8];
        var rule = opacity;
        int lastState = -1;
        int lastOpacity = 0;
        for (int y = 0; y < parentHeight; y++) {
            for (int z = 0; z < half; z++) {
                for (int x = 0; x < half; x++) {
                    // Most of a tile is plain ground or open air.
                    if (2 * y + 1 < childHeight) {
                        int i = index(2 * x, 2 * y, 2 * z), above = i + TILE * TILE;
                        int first = child[i];
                        if (first >>> 8 == 0 || first >>> 16 != 0) {
                            if (child[i + 1] == first && child[i + TILE] == first && child[i + TILE + 1] == first
                                    && child[above] == first && child[above + 1] == first && child[above + TILE] == first
                                    && child[above + TILE + 1] == first) {
                                parent[index(quarterX * half + x, y, quarterZ * half + z)] = first;
                                continue;
                            }
                        }
                    }
                    int count = 0;
                    int sky = 0;
                    int block = 0;
                    int best = -1;
                    int leafMask = 0;
                    for (int layer = 0; layer < 2; layer++) {
                        int childY = 2 * y + layer;
                        if (childY >= childHeight) {
                            continue;
                        }
                        for (int dz = 0; dz < 2; dz++) {
                            for (int dx = 0; dx < 2; dx++) {
                                int voxel = child[index(2 * x + dx, childY, 2 * z + dz)];
                                int state = state(voxel);
                                int opaque;
                                if (state == lastState) {
                                    opaque = lastOpacity;
                                } else {
                                    opaque = state == FILL_STATE ? 3 : state == 0 ? 0 : rule.of(state);
                                    lastState = state;
                                    lastOpacity = opaque;
                                }
                                if (state != 0) {
                                    int score = opaque * 4 + layer * 2 + (state == FILL_STATE ? 0 : 1);
                                    if (layer == 1 && opaque == 2 && Voxelizer.leaves(state)) leafMask |= 1 << count;
                                    candidates[count] = voxel;
                                    scores[count++] = score;
                                    best = Math.max(best, score);
                                }
                                if (opaque < 3) {
                                    sky = Math.max(sky, sky(voxel));
                                    block = Math.max(block, block(voxel));
                                }
                            }
                        }
                    }
                    int result;
                    if (count == 0) {
                        result = value(0, 0, block, sky);
                    } else {
                        // Keep the original opacity for lighting. Water, glass and lone leaves cannot
                        // replace the ground, and solid blocks above it still win over a crown.
                        if (best < 15 && Integer.bitCount(leafMask) >= 2) {
                            best++;
                            for (; leafMask != 0; leafMask &= leafMask - 1) {
                                scores[Integer.numberOfTrailingZeros(leafMask)] = best;
                            }
                        }
                        result = mostCommon(candidates, scores, count, best);
                        if (rule.of(state(result)) < 3) {
                            result = result & ~255 | block << 4 | sky;
                        }
                    }
                    parent[index(quarterX * half + x, y, quarterZ * half + z)] = result;
                }
            }
        }
    }

    /** The value seen most often among those with the best score. */
    private static int mostCommon(int[] values, int[] scores, int count, int best) {
        int result = 0;
        int resultCount = -1;
        for (int i = 0; i < count; i++) {
            if (scores[i] != best) {
                continue;
            }
            int seen = 0;
            for (int j = 0; j < count; j++) {
                if (scores[j] == best && values[j] == values[i]) {
                    seen++;
                }
            }
            if (seen > resultCount) {
                resultCount = seen;
                result = values[i];
            }
        }
        return result;
    }
}
