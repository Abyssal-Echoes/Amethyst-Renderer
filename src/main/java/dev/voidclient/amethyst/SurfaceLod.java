package dev.voidclient.amethyst;

import static dev.voidclient.amethyst.TerrainBiomes.*;

import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * Unexplored terrain near the player. Build a height field on the Overworld noise lattice,
 * then emit real, axis-aligned voxel rectangles. The temporary field is two-dimensional even
 * at the finest level. Detailed chunks and player edits always own their entire column.
 */
final class SurfaceLod {
    private static final int SIDE = VoxelData.UNIT;
    private static final int AREA = SIDE * SIDE;
    private static final int[] DX = {0, 0, 0, 0, -1, 1};
    private static final int[] DZ = {0, 0, -1, 1, 0, 0};

    /** One per active quadtree leaf. Keep the sampled lattice across mask and voxel rebuilds. */
    static final class Grid {
        private TerrainShapes.Tile source;
        private short[] points;
        private int stride;
        private int spacing;

        void sample(VoxelLod.Key key, TerrainShapes.Tile tile, boolean refine) {
            int baseX = key.x() * key.size(), baseZ = key.z() * key.size();
            int pitch = tile.relief() == null ? 16 : Math.max(4, 2 << key.level());
            boolean extra = refine && pitch >= 8 && tile.relief() != null;
            if (extra) pitch /= 2;
            if (source == tile && spacing == pitch) return;
            int count = key.size() / pitch + 1;
            short[] values = new short[count * count];
            int originX = Math.floorMod(baseX >> 4, TerrainShapes.SIDE);
            int originZ = Math.floorMod(baseZ >> 4, TerrainShapes.SIDE);
            int increment = extra ? 2 : 1;
            for (int z = 0; z < count; z += increment) {
                for (int x = 0; x < count; x += increment) {
                    int dx = x * pitch, dz = z * pitch;
                    values[z * count + x] = tile.relief() != null
                        ? tile.relief().at(baseX + dx, baseZ + dz)
                        : tile.at(originX + (dx >> 4), originZ + (dz >> 4));
                }
            }
            // Probe intermediate points on steep slopes and at the waterline. On smooth
            // ground retain the normal lattice. No extra columns reach the GPU.
            if (extra) {
                for (int z = 0; z < count; z++) {
                    for (int x = 0; x < count; x++) {
                        if (((x | z) & 1) == 0) continue;
                        int origin = (z & ~1) * count + (x & ~1);
                        int dx = 2 * (x & 1), dz = 2 * (z & 1) * count;
                        int a = TerrainShapes.height(values[origin]);
                        int b = TerrainShapes.height(values[origin + dx]);
                        int c = TerrainShapes.height(values[origin + dz]);
                        int d = TerrainShapes.height(values[origin + dx + dz]);
                        int bottom = Math.min(Math.min(a, b), Math.min(c, d));
                        int top = Math.max(Math.max(a, b), Math.max(c, d));
                        boolean rough = top - bottom >= pitch || bottom < tile.sea() && top >= tile.sea();
                        values[z * count + x] = rough ? tile.relief().at(baseX + x * pitch, baseZ + z * pitch)
                            : (short) ((values[origin + dx + dz] & ~511) | (64 + ((a + b + c + d + 2) >> 2)));
                    }
                }
            }
            lands = null;
            biomeStep = 0;
            source = tile;
            points = values;
            stride = count;
            spacing = pitch;
        }

        // Keep the biome lattice with its height field when the explored-chunk mask changes.
        private Land[] lands;
        private int biomeStep, biomeSide, biomePitch;

        void biomes(VoxelLod.Key key, int quality) {
            if (source.biomes() == null) return;
            int step = (16 >> quality) << key.level();
            if (biomeStep == step) return;
            int n = key.size() / step;
            Land[] coarse = new Land[n * n];
            for (int z = 0; z < n; z++) {
                for (int x = 0; x < n; x++) coarse[z * n + x] = resolve(key, x, z, step);
            }
            if (quality == 2) {
                // Refine boundaries between actual biomes. Uniform forest costs one lookup per cell.
                int half = step / 2;
                Land[] fine = new Land[4 * n * n];
                for (int z = 0; z < n; z++) {
                    for (int x = 0; x < n; x++) {
                        int i = z * n + x;
                        Land land = coarse[i];
                        boolean edge = x > 0 && coarse[i - 1] != land || x + 1 < n && coarse[i + 1] != land
                            || z > 0 && coarse[i - n] != land || z + 1 < n && coarse[i + n] != land;
                        for (int v = 2 * z; v < 2 * z + 2; v++) {
                            for (int u = 2 * x; u < 2 * x + 2; u++) {
                                fine[v * 2 * n + u] = edge ? resolve(key, u, v, half) : land;
                            }
                        }
                    }
                }
                lands = fine;
                biomeSide = n * 2;
            } else {
                lands = coarse;
                biomeSide = n;
            }
            biomeStep = step;
            biomePitch = key.size() / biomeSide;
        }

        private Land resolve(VoxelLod.Key key, int x, int z, int step) {
            int surface = (center(x, z, step) & 511) - 64;
            return source.biomes().lookup().at(key.x() * key.size() + x * step + step / 2,
                Math.max(source.sea(), surface) - 1, key.z() * key.size() + z * step + step / 2);
        }

        Land land(int x, int z) {
            if (lands == null) return null;
            return lands[(z / biomePitch) * biomeSide + x / biomePitch];
        }

        /** Integer bilinear interpolation at a voxel center, using twice the coordinate for odd widths. */
        int center(int x, int z, int scale) {
            int u = (2 * x + 1) * scale, v = (2 * z + 1) * scale;
            int span = spacing * 2;
            int at = v / span * stride + u / span;
            u %= span;
            v %= span;
            int a = (points[at] & 511) * (span - u) + (points[at + 1] & 511) * u;
            int b = (points[at + stride] & 511) * (span - u) + (points[at + stride + 1] & 511) * u;
            int elevation = (a * (span - v) + b * v + span * span / 2) / (span * span);
            int climate = points[at + (v >= spacing ? stride : 0) + (u >= spacing ? 1 : 0)];
            return (climate & ~511) | elevation;
        }
    }

    private final int[] elevation = new int[AREA];
    /** Where the real seabed lies under a cell whose elevation was raised to the flat distant one. */
    private final int[] seabed = new int[AREA];
    private final int[] material = new int[AREA];
    private final int[] tint = new int[AREA];
    private final int[] plane = new int[AREA];
    /** For water cells: which sides border a chunk the game draws (1 west, 2 east, 4 north, 8 south). */
    private final int[] shore = new int[AREA];
    private final int[] waterTint = new int[AREA];
    /** Snow that is only a layer on top of soil. */
    private final boolean[] layer = new boolean[AREA];
    /** The color of the grass itself, without the shade its top may lie in. */
    private final int[] edgeTint = new int[AREA];
    /** Sky light on the ground, which water takes a level from for every block. */
    private final int[] light = new int[AREA];
    // Floating ice: the frozen sea surface and iceberg tops, in voxels like the elevation (0 = none).
    private final boolean[] ice = new boolean[AREA];
    private final int[] berg = new int[AREA];
    private final int[] bergTile = new int[AREA];
    private int packedIce, blueIce, seaIce, snowTop;
    private boolean floating;
    private boolean canopy;
    /** For {@link #tops}: ground right under a crown, which no face has to show but any may cover. */
    private static final int BURIED = -1;
    /** The side of a grass block: soil under a tinted edge. */
    private static final int GRASS_SIDE = GROUND_TYPES;
    /** The side of a block of soil under a layer of snow. */
    private static final int SNOWY_SIDE = GROUND_TYPES + 1;
    /** How far down soil reaches below grass before the rock begins, in blocks. */
    private static final int SOIL_DEPTH = 4;
    private final int[] tiles = new int[GROUND_TYPES + 2];
    private final ForestLod forest = new ForestLod();
    private final SeaPlants plants = new SeaPlants();
    private int[] data = new int[8192];
    private int end;
    private static final int WATER_INSET = 2;
    private int sea, scale, low, high, drop;
    private int span, side, area;

    static Block block(int ground) {
        return switch (ground) {
            case GRASS -> Blocks.GRASS_BLOCK;
            case SOIL -> Blocks.DIRT;
            case SAND -> Blocks.SAND;
            case SNOW -> Blocks.SNOW_BLOCK;
            case WATER -> Blocks.WATER;
            case GRAVEL -> Blocks.GRAVEL;
            case RED_SAND -> Blocks.RED_SAND;
            case PODZOL -> Blocks.PODZOL;
            case MYCELIUM -> Blocks.MYCELIUM;
            case MUD -> Blocks.MUD;
            default -> Blocks.STONE;
        };
    }

    static int top(Block block) {
        return Math.max(0, LodModels.model(Block.getId(block.defaultBlockState())).tiles()[1]);
    }

    void textures() {
        for (int ground = 0; ground < GROUND_TYPES; ground++) tiles[ground] = top(block(ground));
        tiles[GRASS_SIDE] = Math.max(0, LodModels.overgrownSide());
        tiles[SNOWY_SIDE] = Math.max(0, LodModels.model(Block.getId(Blocks.GRASS_BLOCK.defaultBlockState()
            .setValue(BlockStateProperties.SNOWY, true))).tiles()[2]);
        packedIce = top(Blocks.PACKED_ICE);
        blueIce = top(Blocks.BLUE_ICE);
        seaIce = top(Blocks.ICE);
        snowTop = top(Blocks.SNOW_BLOCK);
        forest.textures();
        plants.textures();
    }

    LodMesher.Mesh add(Grid grid, TerrainShapes.Tile tile, VoxelLod.Key key, BitSet covered,
            LodMesher.Mesh detail, int minY) {
        return add(grid, tile, key, covered, detail, minY, 1);
    }

    LodMesher.Mesh add(Grid grid, TerrainShapes.Tile tile, VoxelLod.Key key, BitSet covered,
            LodMesher.Mesh detail, int minY, int horizontalSpan) {
        return add(grid, tile, key, covered, detail, minY, horizontalSpan, false);
    }

    LodMesher.Mesh add(Grid grid, TerrainShapes.Tile tile, VoxelLod.Key key, BitSet covered,
            LodMesher.Mesh detail, int minY, int horizontalSpan, boolean refine) {
        return add(grid, tile, key, covered, detail, minY, horizontalSpan, refine, false);
    }

    LodMesher.Mesh add(Grid grid, TerrainShapes.Tile tile, VoxelLod.Key key, BitSet covered,
            LodMesher.Mesh detail, int minY, int horizontalSpan, boolean refine, boolean vegetation) {
        return add(grid, tile, key, covered, detail, minY, horizontalSpan, refine ? 2 : 1, vegetation);
    }

    LodMesher.Mesh add(Grid grid, TerrainShapes.Tile tile, VoxelLod.Key key, BitSet covered,
            LodMesher.Mesh detail, int minY, int horizontalSpan, int quality, boolean vegetation) {
        span = horizontalSpan;
        side = SIDE / span;
        area = side * side;
        int chunks = key.size() >> 4;
        if (covered.nextClearBit(0) >= chunks * chunks) return detail;
        grid.sample(key, tile, quality == 2);
        grid.biomes(key, quality);
        scale = 1 << key.level();
        sea = Math.floorDiv(tile.sea() - minY + scale / 2, scale);
        // Rounded to this level's cells the water plane lies up to half a cell above the sea, a block at the usual
        // sea level. The shader lowers water tops by this many blocks: standing a block above the detailed water
        // next to them, they left a dark line along the border between the two.
        drop = Math.clamp(minY + sea * scale - tile.sea(), 0, 15);
        low = Integer.MAX_VALUE;
        high = Integer.MIN_VALUE;
        end = 0;
        int pitch = scale * span;
        boolean trees = vegetation && quality > 0 && tile.sea() != -4096;
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int i = z * side + x;
                // Cleared before the covered check: these arrays are reused, and a covered cell kept the iceberg
                // of the tile before, often a finer level's. Drawn at this tile's scale it stood eight or sixteen
                // times taller and wider, a pale pillar far above the land.
                ice[i] = false;
                berg[i] = 0;
                if (covered.get(((z * pitch) >> 4) * chunks + ((x * pitch) >> 4))) {
                    elevation[i] = 0;
                    continue;
                }
                int sample = grid.center(x, z, pitch);
                int y = (sample & 511) - 64;
                int h = Math.clamp((y - minY + scale / 2) / scale, 1, 511);
                // Rounding a shallow river bed up to the water surface would expose its sand.
                if (y < tile.sea() && sea > 1) h = Math.min(h, sea - 1);
                // The distant seabed darkens to one tint beyond 12 blocks. Keep that part flat
                // so deep water merges into large rectangles below the translucent surface. Not beside chunks the
                // game draws: there the wall down from a flattened seabed faced the player through the deeper real
                // ocean, a band along the edge of the loaded area. At its true depth it stays below the real seabed.
                seabed[i] = h;
                if (!besideCovered(covered, x, z, pitch, chunks)) h = Math.max(h, sea - (12 + scale - 1) / scale);
                elevation[i] = h;
                low = Math.min(low, h);
                high = Math.max(high, Math.max(h, sea));
                int heat = (sample >> 9) & 15, wet = (sample >> 13) & 7;
                int depth = Math.min(12, tile.sea() - y);
                Land land = grid.land(x * pitch + pitch / 2, z * pitch + pitch / 2);
                waterTint[i] = land == null ? 0x3f76e4 : land.water();
                if (land != null && y < tile.sea()) ice[i] = land.frozen(key.x() * key.size() + x * pitch + pitch / 2,
                    key.z() * key.size() + z * pitch + pitch / 2, tile.sea());
                int kind = land != null ? land.surface(depth)
                    : depth > 7 ? GRAVEL : depth > 0 || heat >= 13 && wet <= 4 ? SAND
                    : heat <= 4 || y > 148 + (heat - 8) * 9 ? SNOW : GRASS;
                material[i] = kind;
                layer[i] = kind == SNOW && land != null && !land.snowBlocks();
                int grass = land != null ? land.horizon(trees && span > 1) : wet >= 5 ? (heat > 10 ? 0x54ba32 : 0x75b653)
                    : wet <= 2 || heat >= 12 ? 0xb9b559 : heat <= 6 ? 0x86b783 : 0x91bd59;
                tint[i] = edgeTint[i] = kind == GRASS ? grass : 0xffffff;
                // As the game lights it. In full light with a dark tint instead, shader packs lit it unlike the real
                // seabed and that of chunks that arrived: a band in the water around the loaded area.
                light[i] = Math.clamp(15 - (tile.sea() - y), 1, 15);
            }
        }
        floating = icebergs(key, tile, grid, pitch, quality);
        canopy = trees && span == 1 && forest.grow(key, tile, grid, quality, sea, elevation, material);
        // Keep the original direction buckets so existing CPU face culling, shaders and water still work.
        int[] starts = new int[8];
        for (int dir = 0; dir < 7; dir++) {
            starts[dir] = end / 4;
            int from = detail.starts()[dir] * 4;
            int length = detail.starts()[dir + 1] * 4 - from;
            reserve(length);
            System.arraycopy(detail.quads(), from, data, end, length);
            end += length;
            if (dir == 1 || dir == 6) tops(dir == 6);
            else if (dir > 1) walls(dir);
            if (floating && dir == 1) iceTops();
            else if (floating && dir > 1 && dir < 6) bergWalls(dir);
            if (canopy && dir < 6) forest.emit(this, dir, elevation);
            if (vegetation && dir > 1 && dir < 6 && span == 1 && key.level() < SeaPlants.LEVELS) kelp(key, grid, dir);
        }
        starts[7] = end / 4;
        int bottom = minY + low * scale, top = minY + high * scale;
        if (detail.count() > 0) {
            bottom = Math.min(bottom, detail.minY());
            top = Math.max(top, detail.maxY());
        }
        return new LodMesher.Mesh(Arrays.copyOf(data, end), starts, bottom, top);
    }

    private void kelp(VoxelLod.Key key, Grid grid, int dir) {
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int i = z * side + x;
                if (elevation[i] == 0 || elevation[i] >= sea - 1 || ice[i]) continue;
                int localX = x * scale, localZ = z * scale;
                Land land = grid.land(localX + scale / 2, localZ + scale / 2);
                if (land == null || land.kelp() == 0) continue;
                int worldX = key.x() * key.size() + localX, worldZ = key.z() * key.size() + localZ;
                int tall = plants.height(worldX, worldZ, land.kelp());
                if (tall == 0 || scale > 1 && !SeaPlants.faces(worldX, worldZ, dir)) continue;
                // It grows from the real seabed, which may lie below the flat distant one, and never out of the sea.
                int top = Math.min(sea - 1, seabed[i] + Math.max(1, tall / scale));
                int blocks = top - elevation[i];
                if (blocks <= 0) continue;
                reserve(4);
                plants.strip(data, end, x, elevation[i], z, dir, blocks,
                    Math.clamp(15 - (sea - top + blocks / 2) * scale, 1, 15), scale == 1);
                end += 4;
            }
        }
    }

    void vegetation(int x, int y, int z, int dir, int w, int h, int texture, int color, boolean leaves) {
        append(x, y, z, dir, w, h, texture, color, leaves ? DistantMaterial.LEAVES : DistantMaterial.WOOD);
        if (leaves) data[end - 4] |= 1 << 30;
        else if (dir >= 2) data[end - 3] |= 1 << 25; // bark for packs with a separate wood material
        if (dir == 1) high = Math.max(high, y + 1);
    }

    private void tops(boolean water) {
        for (int i = 0; i < area; i++) {
            int h = elevation[i];
            if (h == 0 || water && (h >= sea || ice[i] || berg[i] != 0)) {
                plane[i] = 0;
            } else if (water) {
                plane[i] = sea;
                int x = i % side, z = i / side;
                shore[i] = (x > 0 && elevation[i - 1] == 0 ? 1 : 0) | (x < side - 1 && elevation[i + 1] == 0 ? 2 : 0)
                    | (z > 0 && elevation[i - side] == 0 ? 4 : 0) | (z < side - 1 && elevation[i + side] == 0 ? 8 : 0);
            } else {
                // A little occlusion at the foot of a cliff.
                int east = i % side < side - 1 ? elevation[i + 1] : 0;
                int west = i % side > 0 ? elevation[i - 1] : 0;
                int south = i < area - side ? elevation[i + side] : 0;
                int north = i >= side ? elevation[i - side] : 0;
                int rise = Math.max(Math.max(east, west), Math.max(south, north)) - h;
                if (rise > 0) tint[i] = Colors.shade(tint[i], rise == 1 ? 224 : 195) & 0xffffff;
                plane[i] = canopy && forest.over(i, h) != 0 ? BURIED : h;
            }
        }
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int i = z * side + x;
                int h = plane[i];
                if (h <= 0) continue;
                int width = 1, depth = 1;
                while (x + width < side && same(i, i + width, water)) width++;
                rows: while (z + depth < side) {
                    for (int k = 0; k < width; k++) {
                        if (!same(i, i + depth * side + k, water)) break rows;
                    }
                    depth++;
                }
                for (int k = 0; k < depth; k++) Arrays.fill(plane, i + k * side, i + k * side + width, 0);
                quad(x, h - 1, z, 1, width, depth, water ? WATER : material[i], water ? waterTint[i] : tint[i],
                    water ? 15 : light[i]);
                // Water sits 2/16 below the block top, as in detailed distant terrain and close to the game's 8/9.
                // A full block high, it stood above the real water at the edge of the loaded area with no side
                // facing the player, and the slit under its edge showed as a dark line along the chunk borders.
                if (water) data[end - 4] |= WATER_INSET << 26;
                // Sides along real chunks reach a hair under the real water. The game's water is made of one-block
                // quads that share no corners with these long ones, so pixels along the seam fell between both
                // and showed the seabed as a dashed dark line.
                if (water) data[end - 1] |= shore[i] << 24 | drop << 28;
                x += width - 1;
            }
        }
    }

    private boolean besideCovered(BitSet covered, int x, int z, int pitch, int chunks) {
        for (int k = 0; k < 4; k++) {
            int nx = x + (k == 0 ? -1 : k == 1 ? 1 : 0), nz = z + (k == 2 ? -1 : k == 3 ? 1 : 0);
            if (nx >= 0 && nz >= 0 && nx < side && nz < side
                    && covered.get(((nz * pitch) >> 4) * chunks + ((nx * pitch) >> 4))) {
                return true;
            }
        }
        return false;
    }

    private boolean same(int a, int b, boolean water) {
        if (plane[b] == BURIED) return forest.over(b, elevation[b]) > plane[a];
        return plane[a] == plane[b] && (water ? waterTint[a] == waterTint[b] && shore[a] == shore[b]
            : material[a] == material[b] && tint[a] == tint[b] && light[a] == light[b]);
    }

    private void walls(int dir) {
        int dx = DX[dir], dz = DZ[dir];
        for (int row = 0; row < side; row++) {
            int run = 0, top = 0, bottom = 0, block = 0, bright = 0, color = 0;
            for (int col = 0; col <= side; col++) {
                int x = dx == 0 ? col : row, z = dx == 0 ? row : col;
                int i = z * side + x;
                int h = col == side ? 0 : elevation[i];
                int adjacent = h == 0 || x + dx < 0 || x + dx >= side || z + dz < 0 || z + dz >= side
                    ? 0 : elevation[i + dx + dz * side];
                // Extend perimeter faces below either adjacent resolution to hide cracks on a split.
                int reach = Math.max(4, 32 / scale);
                int floor = adjacent == 0 ? Math.max(0, h - reach) : adjacent;
                // The neighbour past the edge may be real ocean, far deeper than the flat distant seabed: a wall ending
                // above its bottom left a gap to the sky, a pale strip through the water. In steps, to keep faces long.
                if (adjacent == 0 && h != 0 && seabed[i] < h && floor > seabed[i] - reach / 2) {
                    floor = Math.max(0, Math.floorDiv(seabed[i] - reach / 2, reach) * reach);
                }
                // Hidden by a crown on the lower ground in front of it.
                if (adjacent != 0 && adjacent < h && canopy && forest.over(i + dx + dz * side, adjacent) >= h) floor = h;
                int kind = h == 0 ? 0 : layer[i] ? SNOWY_SIDE : material[i];
                int edge = h == 0 ? 0 : edgeTint[i];
                // Under water a wall takes its seabed's light. A bright one stands out as a pale wall through
                // real ocean that is deeper than the distant seabed, at the edge of the loaded area.
                int lit = h == 0 || h >= sea ? 15 : light[i];
                if (run != 0 && (top != h || bottom != floor || block != kind || bright != lit || color != edge)) {
                    int wx = dx == 0 ? x - run : x, wz = dx == 0 ? z : z - run;
                    if (block == GRASS || block == SNOWY_SIDE) {
                        // A wall of a coarse cell stands for a slope of several columns, each with its own edge of
                        // grass and soil below. Rock shows only where one column drops deeper than the soil.
                        // The game's rules lay hardly any soil on the steepest cliffs.
                        int drop = (top - bottom) / span;
                        int deep = drop <= SOIL_DEPTH ? SOIL_DEPTH : Math.max(1, 2 * SOIL_DEPTH - drop);
                        int soil = Math.max(bottom, top - deep * span), grass = Math.max(bottom, top - span);
                        if (soil > bottom) quad(wx, bottom, wz, dir, run, soil - bottom, ROCK, 0xffffff, bright);
                        if (grass > soil) quad(wx, soil, wz, dir, run, grass - soil, SOIL, 0xffffff, bright);
                        quad(wx, grass, wz, dir, run, top - grass,
                            block == GRASS ? GRASS_SIDE : SNOWY_SIDE, color, bright);
                    } else {
                        // Snow lies on top of a cliff, whose face is bare rock. White all the way down, distant
                        // mountains were smooth white slabs.
                        int cap = block == SNOW && top - bottom > 3 ? top - 1 : bottom;
                        if (cap > bottom) quad(wx, bottom, wz, dir, run, cap - bottom, ROCK, 0xffffff, bright);
                        quad(wx, cap, wz, dir, run, top - cap, block, 0xffffff, bright);
                    }
                    run = 0;
                }
                if (h > floor) {
                    run++;
                    top = h;
                    bottom = floor;
                    low = Math.min(low, floor);
                    block = kind;
                    bright = lit;
                    color = edge;
                }
            }
        }
    }

    /**
     * Vanilla's iceberg features: on average one packed-ice berg every 16 chunks and one blue-ice berg every 200,
     * in biomes whose feature list has them. Sizes follow the feature's ranges (round bergs 3-17 blocks above the
     * water and up to 11 wide, a tenth of them spires up to 43 high; flat elliptic floes 6-11 high and up to 22
     * long). They are not copies of the generated blocks; the real chunk replaces them once it is loaded.
     */
    private boolean icebergs(VoxelLod.Key key, TerrainShapes.Tile tile, Grid grid, int pitch, int quality) {
        boolean any = false;
        for (int i = 0; i < area; i++) any |= ice[i];
        if (tile.biomes() == null || pitch > 8 || quality == 0) return any;
        long seed = tile.biomes().seed() ^ 0x1ce6e7a5L;
        int chunks = key.size() >> 4;
        int baseX = key.x() * key.size(), baseZ = key.z() * key.size();
        for (int cz = 0; cz < chunks; cz++) {
            for (int cx = 0; cx < chunks; cx++) {
                int chunkX = (baseX >> 4) + cx, chunkZ = (baseZ >> 4) + cz;
                int roll = ForestLod.hash(chunkX, chunkZ, seed);
                boolean packed = Integer.remainderUnsigned(roll, 16) == 0;
                boolean blue = Integer.remainderUnsigned(roll >>> 4, 200) == 0;
                if (!packed && !blue) continue;
                int shape = ForestLod.hash(chunkX * 31 + 7, chunkZ * 17 + 3, seed);
                int bx = cx * 16 + (shape & 15), bz = cz * 16 + (shape >>> 4 & 15);
                int cell = (bz / pitch) * side + bx / pitch;
                if (elevation[cell] == 0 || elevation[cell] >= sea) continue;
                Land land = grid.land(bx, bz);
                if (land == null || (land.icebergs() & (blue && !packed ? 2 : 1)) == 0) continue;
                any |= berg(bx, bz, shape, blue && !packed ? blueIce : packedIce, pitch);
            }
        }
        return any;
    }

    private boolean berg(int bx, int bz, int shape, int texture, int pitch) {
        boolean ellipse = (shape >>> 8 & 7) < 2;
        boolean spire = !ellipse && (shape >>> 11 & 15) == 0;
        boolean snowy = (shape >>> 15 & 3) == 0;
        int height = ellipse ? 6 + (shape >>> 17 & 7) % 6 : 3 + (shape >>> 17 & 15) % 15;
        if (spire) height += 7 + (shape >>> 21 & 15) % 19;
        double radius = ellipse ? 7 + (shape >>> 21 & 3) + 1 : Math.max(2, Math.min(height + 1, 11)) / 2.0 + 0.5;
        double minor = ellipse ? 3 + (shape >>> 23 & 3) : radius;
        double angle = (shape >>> 25 & 127) * Math.PI / 64;
        double cos = Math.cos(angle), sin = Math.sin(angle);
        int reach = (int) Math.ceil(radius / pitch) + 1;
        int ox = bx / pitch, oz = bz / pitch;
        boolean placed = false;
        for (int v = oz - reach; v <= oz + reach; v++) {
            for (int u = ox - reach; u <= ox + reach; u++) {
                if (u < 0 || v < 0 || u >= side || v >= side) continue;
                int i = v * side + u;
                if (elevation[i] == 0 || elevation[i] >= sea) continue;
                double dx = u * pitch + pitch / 2.0 - bx, dz = v * pitch + pitch / 2.0 - bz;
                double a = (dx * cos + dz * sin) / radius, b = (dz * cos - dx * sin) / minor;
                double d = Math.sqrt(a * a + b * b);
                if (d >= 1) continue;
                // Domes for floes and ordinary bergs, a steeper cone for spires.
                double rise = height * (spire ? 1 - d : 1 - d * d);
                int top = sea + (int) Math.round(rise / scale);
                if (top <= sea || top <= berg[i]) continue;
                berg[i] = top;
                bergTile[i] = snowy && d < 0.6 ? snowTop : texture;
                placed = true;
            }
        }
        return placed;
    }

    private void iceTops() {
        for (int i = 0; i < area; i++) plane[i] = berg[i] != 0 ? berg[i] : ice[i] ? sea : 0;
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int i = z * side + x;
                int h = plane[i];
                if (h == 0) continue;
                int texture = berg[i] != 0 ? bergTile[i] : seaIce;
                int width = 1, depth = 1;
                while (x + width < side && plane[i + width] == h && tileAt(i + width) == texture) width++;
                rows: while (z + depth < side) {
                    for (int k = 0; k < width; k++) {
                        int j = i + depth * side + k;
                        if (plane[j] != h || tileAt(j) != texture) break rows;
                    }
                    depth++;
                }
                for (int k = 0; k < depth; k++) Arrays.fill(plane, i + k * side, i + k * side + width, 0);
                cell(x, h - 1, z, 1, width, depth, texture, texture == snowTop ? DistantMaterial.SNOW : DistantMaterial.UNKNOWN);
                high = Math.max(high, h);
                x += width - 1;
            }
        }
    }

    private int tileAt(int i) {
        return berg[i] != 0 ? bergTile[i] : seaIce;
    }

    /** Iceberg sides from the water line (or a lower neighbouring berg) to the top. */
    private void bergWalls(int dir) {
        int dx = DX[dir], dz = DZ[dir];
        for (int row = 0; row < side; row++) {
            int run = 0, top = 0, bottom = 0;
            for (int col = 0; col <= side; col++) {
                int x = dx == 0 ? col : row, z = dx == 0 ? row : col;
                int i = z * side + x;
                int h = col == side ? 0 : berg[i];
                int floor = sea;
                if (h != 0 && x + dx >= 0 && x + dx < side && z + dz >= 0 && z + dz < side) {
                    int j = i + dx + dz * side;
                    floor = Math.max(sea, Math.max(berg[j], elevation[j] == 0 ? 0 : elevation[j]));
                }
                if (run != 0 && (top != h || bottom != floor || h <= floor)) {
                    cell(dx == 0 ? x - run : x, bottom, dx == 0 ? z : z - run, dir, run, top - bottom, packedIce,
                        DistantMaterial.UNKNOWN);
                    run = 0;
                }
                if (h > floor) {
                    run++;
                    top = h;
                    bottom = floor;
                }
            }
        }
    }

    private void cell(int x, int y, int z, int dir, int w, int h, int texture, int material) {
        x = x * span + (dir == 5 ? span - 1 : 0);
        z = z * span + (dir == 3 ? span - 1 : 0);
        w *= span;
        if (dir <= 1) h *= span;
        append(x, y, z, dir, w, h, texture, 0xffffff, material);
    }

    private void reserve(int extra) {
        if (end + extra > data.length) data = Arrays.copyOf(data, Math.max(end + extra, data.length * 2));
    }

    private void quad(int x, int y, int z, int dir, int w, int h, int material, int color, int light) {
        x = x * span + (dir == 5 ? span - 1 : 0);
        z = z * span + (dir == 3 ? span - 1 : 0);
        w *= span;
        if (dir <= 1) h *= span;
        append(x, y, z, dir, w, h, tiles[material], color, DistantMaterial.surface(
            material == GRASS_SIDE ? GRASS : material == SNOWY_SIDE ? SNOW : material));
        data[end - 3] += light - 15 << 16;
        if (material == GRASS_SIDE) {
            // Only part of its pixels take the tint.
            data[end - 4] |= 1 << 31;
            data[end - 3] &= ~(1 << 24);
        }
    }

    private void append(int x, int y, int z, int dir, int w, int h, int texture, int color, int material) {
        reserve(4);
        data[end++] = x | y << 7 | z << 16 | dir << 23;
        data[end++] = w - 1 | (h - 1) << 7 | 15 << 16 | 1 << 24 | DistantMaterial.bits(material);
        data[end++] = texture;
        data[end++] = color;
    }
}
