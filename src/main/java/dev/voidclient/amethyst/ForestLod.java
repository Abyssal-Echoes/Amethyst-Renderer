package dev.voidclient.amethyst;

import static dev.voidclient.amethyst.TerrainBiomes.*;

import java.util.Arrays;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** A single layer of connected crowns above the ground. No dense 3D voxel array or extra draw pass. */
final class ForestLod {
    private static final int SIDE = VoxelData.UNIT;
    private static final Tree[] SPECIES = Tree.values();
    private final int[][] leaf = new int[SPECIES.length][6], log = new int[SPECIES.length][6];
    private final int[] roof = new int[SIDE * SIDE], base = new int[SIDE * SIDE];
    private final int[] colors = new int[SIDE * SIDE], plane = new int[SIDE * SIDE];
    private final int[] stems = new int[6 * SIDE * SIDE / 4];
    private int snow;
    private int stemEnd, stride, size, scale;
    private boolean detailed;

    void textures() {
        snow = Math.max(0, LodModels.model(Block.getId(Blocks.SNOW_BLOCK.defaultBlockState())).tiles()[1]);
        texture(Tree.OAK, Blocks.OAK_LOG, Blocks.OAK_LEAVES);
        texture(Tree.DARK_OAK, Blocks.DARK_OAK_LOG, Blocks.DARK_OAK_LEAVES);
        texture(Tree.BIRCH, Blocks.BIRCH_LOG, Blocks.BIRCH_LEAVES);
        texture(Tree.SPRUCE, Blocks.SPRUCE_LOG, Blocks.SPRUCE_LEAVES);
        texture(Tree.PALE_OAK, Blocks.PALE_OAK_LOG, Blocks.PALE_OAK_LEAVES);
        texture(Tree.JUNGLE, Blocks.JUNGLE_LOG, Blocks.JUNGLE_LEAVES);
        texture(Tree.ACACIA, Blocks.ACACIA_LOG, Blocks.ACACIA_LEAVES);
        texture(Tree.CHERRY, Blocks.CHERRY_LOG, Blocks.CHERRY_LEAVES);
        texture(Tree.MANGROVE, Blocks.MANGROVE_LOG, Blocks.MANGROVE_LEAVES);
        texture(Tree.RED_POPLAR, Blocks.POPLAR_LOG, Blocks.RED_POPLAR_LEAVES);
        texture(Tree.ORANGE_POPLAR, Blocks.POPLAR_LOG, Blocks.ORANGE_POPLAR_LEAVES);
        texture(Tree.YELLOW_POPLAR, Blocks.POPLAR_LOG, Blocks.YELLOW_POPLAR_LEAVES);
        texture(Tree.RED_CAP, Blocks.MUSHROOM_STEM, Blocks.RED_MUSHROOM_BLOCK);
        texture(Tree.BROWN_CAP, Blocks.MUSHROOM_STEM, Blocks.BROWN_MUSHROOM_BLOCK);
    }

    private void texture(Tree tree, Block trunk, Block leaves) {
        var bark = LodModels.model(Block.getId(trunk.defaultBlockState())).tiles();
        var crown = LodModels.model(Block.getId(leaves.defaultBlockState())).tiles();
        for (int face = 0; face < 6; face++) {
            log[tree.ordinal()][face] = Math.max(0, bark[face]);
            leaf[tree.ordinal()][face] = Math.max(0, crown[face]);
        }
    }

    static int hash(int x, int z, long seed) {
        long h = seed ^ x * 0x9e3779b97f4a7c15L ^ z * 0x632be59bd9b4e019L;
        h = (h ^ h >>> 30) * 0xbf58476d1ce4e5b9L;
        h = (h ^ h >>> 27) * 0x94d049bb133111ebL;
        return (int) (h ^ h >>> 31);
    }

    boolean grow(VoxelLod.Key key, TerrainShapes.Tile tile, SurfaceLod.Grid grid, int quality,
            int sea, int[] height, int[] ground) {
        scale = 1 << key.level();
        detailed = quality == 2;
        boolean individual = scale == 1 || detailed && scale == 2;
        // Stands are one voxel wide. Two-voxel stands drew 8 and 16 block wide boxes at the coarser levels.
        stride = 1;
        size = SIDE / stride;
        Arrays.fill(roof, 0, size * size, 0);
        stemEnd = 0;
        long seed = tile.biomes() == null ? 0L : tile.biomes().seed();
        int step = individual ? 4 / scale : stride;
        boolean populated = false;
        for (int z = 0; z < SIDE; z += step) {
            for (int x = 0; x < SIDE; x += step) {
                int wx = key.x() * key.size() + x * scale, wz = key.z() * key.size() + z * scale;
                int random = hash(wx >> 2, wz >> 2, seed);
                int cx = Math.min(SIDE - 1, x + (random >>> 12 & 3) / scale);
                int cz = Math.min(SIDE - 1, z + (random >>> 14 & 3) / scale);
                int i = cz * SIDE + cx;
                int h = height[i];
                if (h == 0 || h >= 480 || ground[i] == ROCK || ground[i] == SAND || ground[i] == GRAVEL
                        || ground[i] == RED_SAND) continue;
                // Steep ground is bare stone or snow in vanilla's surface rules: no trees grow there.
                if (steep(height, cx, cz, h)) continue;
                Land land = grid.land(cx * scale + scale / 2, cz * scale + scale / 2);
                if (land != null && ground[i] == SNOW && land.forest() != Forest.NONE && tile.biomes() != null) {
                    // The biome lattice is coarse. Mountain biomes depend on altitude, so the grove or taiga of
                    // a lower slope can reach a bare peak. Check the biome at this column's own surface.
                    int y = (grid.center(cx, cz, scale) & 511) - 64;
                    land = tile.biomes().lookup().at(wx + (cx - x) * scale + scale / 2, Math.max(sea(tile), y) - 1,
                        wz + (cz - z) * scale + scale / 2);
                }
                Forest forest;
                int leaves;
                if (land != null) {
                    forest = land.forest();
                    leaves = land.leaves();
                } else {
                    int climate = grid.center(cx, cz, scale);
                    int wet = climate >>> 13 & 7, heat = climate >>> 9 & 15;
                    if (wet < 3 || heat < 2 || (climate & 511) - 64 > 148) continue;
                    forest = heat <= 6 ? Forest.TAIGA : Forest.MIXED;
                    leaves = 0x67963d;
                }
                if (forest == Forest.NONE || h < sea && (forest != Forest.MANGROVE || (sea - h) * scale > 2)) continue;
                if (individual ? (random & 4095) >= forest.threshold : (random & 4095) * 100 >= forest.cover * 4096) continue;
                Tree tree = individual || detailed && scale == 4
                    ? forest.choose((random >>> 16 & 255) * 100 >> 8) : forest.main;
                int tint = tree.tint(leaves);
                int shade = !detailed ? 229 : scale >= 8 ? 219 + (random >>> 26 & 1) * 20
                    : 217 + (random >>> 26 & 3) * 12;
                int color = tree.ordinal() << 24 | Colors.shade(tint, shade) & 0xffffff;
                if (ground[i] == SNOW && tree == Tree.SPRUCE && (random & 3) != 0) color |= 1 << 31;
                if (individual) {
                    crown(cx, cz, h, height, tree, forest, random, color);
                } else {
                    // Once a tree is less than two voxels wide, represent the whole stand by its
                    // projected coverage. Quantized heights and tints allow adjacent roofs to merge.
                    int j = cz * size + cx; // the column whose height and ownership were checked
                    int tall = forest.tall();
                    int rise = Math.max(1, (tall + (detailed ? (random >>> 29) - 3 : 0) + scale / 2) / scale);
                    base[j] = h;
                    roof[j] = h + rise;
                    colors[j] = color;
                }
                populated = true;
            }
        }
        return populated;
    }

    private static int sea(TerrainShapes.Tile tile) {
        return tile.sea();
    }

    private static boolean steep(int[] height, int x, int z, int h) {
        int rise = 0;
        if (x > 0 && height[z * SIDE + x - 1] != 0) rise = Math.max(rise, Math.abs(height[z * SIDE + x - 1] - h));
        if (x + 1 < SIDE && height[z * SIDE + x + 1] != 0) rise = Math.max(rise, Math.abs(height[z * SIDE + x + 1] - h));
        if (z > 0 && height[(z - 1) * SIDE + x] != 0) rise = Math.max(rise, Math.abs(height[(z - 1) * SIDE + x] - h));
        if (z + 1 < SIDE && height[(z + 1) * SIDE + x] != 0) rise = Math.max(rise, Math.abs(height[(z + 1) * SIDE + x] - h));
        return rise >= 2;
    }

    private void crown(int x, int z, int h, int[] height, Tree tree, Forest forest, int random, int color) {
        boolean broad = tree == Tree.DARK_OAK || tree == Tree.PALE_OAK || tree == Tree.MANGROVE || tree == Tree.CHERRY;
        boolean conifer = tree == Tree.SPRUCE;
        boolean giant = (random & 127) < forest.giants && (conifer || tree == Tree.JUNGLE);
        int tall = giant ? 18 + (random >>> 28 & 7) : conifer ? 10 : forest == Forest.TALL_BIRCH ? 11
            : tree == Tree.JUNGLE ? 12 : broad ? 9 : tree == Tree.BIRCH ? 8 : 7;
        int tip = h + (tall + (random >>> 24 & 3) - 1 + scale / 2) / scale;
        int depth = tree == Tree.BROWN_CAP ? 1 : tree == Tree.ACACIA ? 2 : conifer ? (giant ? 11 : 7) : broad ? 5 : 4;
        int bottom = Math.max(h + 1, tip - Math.max(1, (depth + scale / 2) / scale));
        boolean wide = giant || broad || tree == Tree.ACACIA || tree == Tree.BROWN_CAP;
        int radius = (wide ? 3 : 2) / scale;
        int trunk = (tree == Tree.DARK_OAK || tree == Tree.PALE_OAK || giant) && scale == 1 ? 2 : 1;
        if (trunk == 2 && (x + 1 == SIDE || z + 1 == SIDE || height[z * SIDE + x + 1] == 0
                || height[(z + 1) * SIDE + x] == 0 || height[(z + 1) * SIDE + x + 1] == 0)) trunk = 1;
        stems[stemEnd++] = x;
        stems[stemEnd++] = z;
        stems[stemEnd++] = h;
        stems[stemEnd++] = bottom - h;
        stems[stemEnd++] = trunk;
        stems[stemEnd++] = tree.ordinal();

        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int u = x + dx, v = z + dz;
                if (u < 0 || v < 0 || u >= SIDE || v >= SIDE) continue;
                int at = v * SIDE + u;
                if (height[at] == 0) continue; // real chunk or near field owns this entire column
                int edge = Math.max(Math.abs(dx), Math.abs(dz));
                int taxicab = Math.abs(dx) + Math.abs(dz);
                if (taxicab == radius * 2 && tree != Tree.BROWN_CAP && (radius > 1 || !wide)) continue;
                int drop = 0;
                if (conifer) drop = edge * (giant ? 3 : 2);
                else if (detailed && depth > 2 && edge != 0) {
                    drop = edge == radius ? 1 : 0;
                    if (radius > 1 && taxicab > radius && ((random >>> (dx + 4 * dz + 16)) & 1) != 0) drop++;
                }
                int top = Math.max(bottom + 1, tip - drop);
                if (height[at] >= top || roof[at] >= top) continue;
                roof[at] = top;
                base[at] = Math.max(bottom, height[at]);
                colors[at] = color;
            }
        }
    }

    /** How high a crown that stands right on the ground reaches over a cell with it, or 0: it hides what is below. */
    int over(int cell, int ground) {
        return roof[cell] != 0 && base[cell] <= ground ? roof[cell] : 0;
    }

    void emit(SurfaceLod out, int dir, int[] height) {
        if (dir < 2) {
            if (dir == 1 || stemEnd != 0) caps(out, dir);
            return;
        }
        for (int i = 0; i < stemEnd; i += 6) {
            int w = stems[i + 4];
            out.vegetation(stems[i] + (dir == 5 ? w - 1 : 0), stems[i + 2], stems[i + 1] + (dir == 3 ? w - 1 : 0),
                dir, w, stems[i + 3], log[stems[i + 5]][dir], 0xffffff, false);
        }
        boolean alongX = dir <= 3;
        int offset = dir == 2 || dir == 4 ? -1 : 1;
        for (int row = 0; row < size; row++) {
            boolean border = row + offset < 0 || row + offset >= size;
            int run = 0, bottom = 0, top = 0, color = 0;
            for (int col = 0; col <= size; col++) {
                int i = alongX ? row * size + col : col * size + row;
                int h = col == size ? 0 : roof[i];
                int floor = h == 0 ? 0 : base[i];
                if (!border && h != 0) {
                    int other = i + (alongX ? size : 1) * offset;
                    // The ground beside it may be as high as the crown.
                    if (height[other] >= h) h = floor = 0;
                    if (h != 0 && roof[other] != 0) {
                        if (base[other] <= floor) floor = Math.max(floor, roof[other]);
                        else if (roof[other] >= h) h = Math.min(h, base[other]);
                    }
                }
                if (run != 0 && (col == size || top != h || bottom != floor || colors[i] != color)) {
                    int x = (alongX ? col - run : row) * stride + (dir == 5 ? stride - 1 : 0);
                    int z = (alongX ? row : col - run) * stride + (dir == 3 ? stride - 1 : 0);
                    out.vegetation(x, bottom, z, dir, run * stride, top - bottom,
                        leaf[color >>> 24 & 127][dir], color & 0xffffff, true);
                    run = 0;
                }
                if (h > floor) {
                    run++;
                    bottom = floor;
                    top = h;
                    color = colors[i];
                }
            }
        }
    }

    private void caps(SurfaceLod out, int dir) {
        for (int i = 0; i < size * size; i++) plane[i] = roof[i] == 0 ? 0 : dir == 1 ? roof[i] - 1 : base[i];
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) {
                int i = z * size + x;
                int y = plane[i];
                if (y == 0) continue;
                int w = 1, d = 1, color = colors[i];
                while (x + w < size && plane[i + w] == y && colors[i + w] == color) w++;
                rows: while (z + d < size) {
                    for (int k = i + d * size; k < i + d * size + w; k++) {
                        if (plane[k] != y || colors[k] != color) break rows;
                    }
                    d++;
                }
                for (int row = 0; row < d; row++) Arrays.fill(plane, i + row * size, i + row * size + w, 0);
                boolean snowy = dir == 1 && color < 0;
                out.vegetation(x * stride, y, z * stride, dir, w * stride, d * stride,
                    snowy ? snow : leaf[color >>> 24 & 127][dir], snowy ? 0xffffff : color & 0xffffff, !snowy);
                x += w - 1;
            }
        }
    }
}
