package dev.voidclient.amethyst;

import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/** Adds a continuous height grid to the empty parts of a voxel unit. The same 16-byte instances go through
 * the ordinary terrain, depth and shader pack passes. No CPU voxel volumes are needed for unexplored units. */
final class ShapeMesher {
    private static final int UP = 1;
    private static final int GRASS = 0x91bd59;
    /** The rise over a chunk from which rock shows instead of grass: more than the soil is deep at every block. */
    private static final int STEEP = 48;
    private static final int WATER = 0x3f76e4;
    private final int grass, stone, water;
    private final int[] groundTiles = new int[TerrainBiomes.GROUND_TYPES];
    private final int minY;
    private int[] data;
    private int length;

    ShapeMesher(int minY) {
        this(minY, tile(Blocks.GRASS_BLOCK), tile(Blocks.SAND), tile(Blocks.STONE), tile(Blocks.SNOW_BLOCK),
            tile(Blocks.WATER));
        groundTiles[TerrainBiomes.RED_SAND] = tile(Blocks.RED_SAND);
        groundTiles[TerrainBiomes.PODZOL] = tile(Blocks.PODZOL);
        groundTiles[TerrainBiomes.MYCELIUM] = tile(Blocks.MYCELIUM);
        groundTiles[TerrainBiomes.GRAVEL] = tile(Blocks.GRAVEL);
        groundTiles[TerrainBiomes.MUD] = tile(Blocks.MUD);
    }

    ShapeMesher(int minY, int grass, int sand, int stone, int snow, int water) {
        this.minY = minY;
        this.grass = grass;
        this.stone = stone;
        this.water = water;
        Arrays.fill(groundTiles, grass);
        groundTiles[TerrainBiomes.SAND] = sand;
        groundTiles[TerrainBiomes.ROCK] = stone;
        groundTiles[TerrainBiomes.SNOW] = snow;
    }

    private static int tile(Block block) {
        return Math.max(0, LodModels.model(Block.getId(block.defaultBlockState())).tiles()[UP]);
    }

    /** A negative step specifies horizontal voxels per column. A positive step specifies
     * chunks per far grid cell. Never span a chunk boundary in a mixed voxel unit. */
    static int step(int level, double blocks, int detail) {
        if (level < (detail == 0 ? 3 : 4)) {
            return level == 3 && detail == 1 || level == 2 && detail == 0 ? -2 : -1;
        }
        int chunks = (int) blocks >> 4;
        if (detail == 2) return chunks < 384 ? 1 : chunks < 896 ? 2 : chunks < 1536 ? 4 : 8;
        if (detail == 1) return chunks < 448 ? 2 : chunks < 896 ? 4 : chunks < 1536 ? 8 : 16;
        return chunks < 256 ? 2 : chunks < 512 ? 4 : chunks < 1024 ? 8 : 16;
    }

    /** Coordinates use the local chunk grid, with an extra row and column shared with adjacent tiles. */
    LodMesher.Mesh add(TerrainShapes.Tile tile, VoxelLod.Key key, int step, BitSet covered, LodMesher.Mesh detail) {
        return add(tile, key, step, covered, detail, 1, false);
    }

    LodMesher.Mesh add(TerrainShapes.Tile tile, VoxelLod.Key key, int step, BitSet covered, LodMesher.Mesh detail,
            int quality, boolean trees) {
        int side = key.size() >> 4;
        if (covered.nextClearBit(0) >= side * side) return detail;
        // A cell containing an explored or normally rendered chunk must never span multiple chunks.
        if (!covered.isEmpty()) step = 1;
        int originX = Math.floorMod(key.x() * side, TerrainShapes.SIDE);
        int originZ = Math.floorMod(key.z() * side, TerrainShapes.SIDE);
        int sea = tile.sea();
        // One biome sample can tint many horizon patches. Keep the budget bounded at extreme radii.
        int biomeStep = Math.min(side, Math.max(quality == 2 && step == 1 ? 2 : 16 >> quality, step * 2));
        int biomeSide = side / biomeStep;
        var palette = tile.biomes() == null ? null : new TerrainBiomes.Land[biomeSide * biomeSide];
        int[] starts = detail.starts().clone();
        int cells = side / step;
        data = new int[detail.quads().length + 4 * (2 * cells * cells + 4 * cells)];
        int cut = starts[2] * 4;
        System.arraycopy(detail.quads(), 0, data, 0, cut);
        length = cut;
        int high = detail.count() == 0 ? sea : Math.max(sea, detail.maxY());
        int low = detail.count() == 0 ? Integer.MAX_VALUE : detail.minY();
        // Forests stand as high as the trees nearer by, without a face more.
        byte[] crowns = palette != null && trees && quality > 0 ? crowns(tile, key, side, step, biomeStep, palette) : null;
        FarSurface far = side == TerrainShapes.SIDE && covered.isEmpty() ? new FarSurface(tile, step, crowns) : null;
        // Emit opaque ground first and flat water last, so the actual sea floor is present under translucent water.
        for (int pass = 0; pass < 2; pass++) {
            for (int z = 0; z < side; z += step) {
                for (int x = 0; x < side; x += step) {
                    int local = z * side + x;
                    if (covered.get(local)) continue;
                    int u = x / step, v = z / step;
                    int span = far == null ? 1 : far.span(u, v, pass == 1);
                    if (span == 0) continue;
                    int size = span * step;
                    int width = Integer.numberOfTrailingZeros(size);
                    int sx = originX + x, sz = originZ + z;
                    short sample = tile.at(sx, sz);
                    int row = v * (cells + 1) + u, below = row + cells + 1;
                    int ax = far != null ? far.quarterHeight(u, v) : height(tile, sx, sz, crowns, row);
                    int bx = far != null ? far.quarterHeight(u, v + span) : height(tile, sx, sz + step, crowns, below);
                    int cx = far != null ? far.quarterHeight(u + span, v) : height(tile, sx + step, sz, crowns, row + 1);
                    int dx = far != null ? far.quarterHeight(u + span, v + span)
                        : height(tile, sx + step, sz + step, crowns, below + 1);
                    int a = ax >> 2, b = bx >> 2, c = cx >> 2, d = dx >> 2;
                    int bottom = Math.min(Math.min(a, b), Math.min(c, d));
                    TerrainBiomes.Land land = null;
                    if (palette != null) {
                        int px = (x + size / 2) / biomeStep, pz = (z + size / 2) / biomeStep;
                        int index = pz * biomeSide + px;
                        land = land(tile, key, side, biomeStep, palette, index);
                    }
                    if (pass == 1) {
                        // Water just below the block top (three quarters up the top water block, in this grid's
                        // quarter steps), as real water at 8/9: a full block high it stood above real water at the
                        // edge of the loaded area, and the slit under its edge showed as a dark line.
                        if (far != null || bottom < sea) quad(x, z, width, 0, sea - 1, sea - 1, sea - 1, sea - 1,
                            water, (land == null ? WATER : land.water()) | 0xff << 24, DistantMaterial.WATER);
                        continue;
                    }
                    int top = Math.max(Math.max(a, b), Math.max(c, d));
                    int y = (a + b + c + d) >> 2;
                    int heat = (sample >>> 9) & 15;
                    int humidity = (sample >>> 13) & 7;
                    boolean desert = heat >= 13 && humidity <= 4;
                    int ground = y < sea - 3 ? TerrainBiomes.ROCK : y <= sea && bottom < sea || desert ? TerrainBiomes.SAND
                        : heat <= 4 || y > 150 + (heat - 8) * 9 ? TerrainBiomes.SNOW
                        : top - bottom > STEEP * size ? TerrainBiomes.ROCK : TerrainBiomes.GRASS;
                    int material = groundTiles[ground];
                    int green = humidity >= 5 ? (heat > 10 ? 0x54ba32 : 0x75b653)
                        : humidity <= 2 || heat >= 12 ? 0xb9b559 : heat <= 6 ? 0x86b783 : GRASS;
                    if (land != null) {
                        ground = land.surface(sea - y);
                        material = groundTiles[ground];
                        if (material == grass && top - bottom > STEEP * size) {
                            material = stone;
                            ground = TerrainBiomes.ROCK;
                        }
                        green = land.horizon(trees && quality > 0);
                        // Single patches are forest or clearing, as the trees nearer by leave them. Larger ones are
                        // too far away to tell.
                        if (trees && quality > 0 && size == 1 && y >= sea && land.forest().cover >= 10
                                && (ground == TerrainBiomes.GRASS || ground == TerrainBiomes.PODZOL
                                    || ground == TerrainBiomes.SNOW)) {
                            int random = ForestLod.hash(key.x() * side + x, key.z() * side + z, tile.biomes().seed());
                            if ((random & 4095) * 100 < land.forest().cover * 4096) {
                                ground = TerrainBiomes.GRASS;
                                material = grass;
                                green = Colors.shade(land.canopy(), 215 + (random >>> 26 & 3) * 13);
                            } else {
                                green = land.grass();
                            }
                        }
                    }
                    // A fixed diffuse slope term keeps the relief visible without a per-pixel normal calculation.
                    int shade = Math.clamp(228 + (a - d) * 3 / size, 152, 255);
                    if (y < sea) shade = Math.max(42, shade - 24 * (sea - y));
                    int tint = Colors.shade(material == grass ? green : 0xffffff, shade) & 0xffffff;
                    quad(x, z, width, 0, a, b, c, d, material, tint | (ax & 3) << 24 | (bx & 3) << 26
                        | (cx & 3) << 28 | (dx & 3) << 30, DistantMaterial.surface(ground));
                    low = Math.min(low, bottom);
                    high = Math.max(high, top + (far == null ? 0 : 1));
                    // Short skirts close the gaps to coarser grids and the vertical steps to real voxels.
                    int base = Math.max(minY, bottom - Math.max(32, step * 8));
                    // Under water the skirts take the seabed's shade: light grey, they showed through real ocean at
                    // the edge of the loaded area as a pale wall.
                    int skirt = top < sea ? Colors.shade(0xffffff, shade) & 0xffffff : 0x999999;
                    if (x == 0 || z == 0 || z + size == side || x + size == side) low = Math.min(low, base);
                    if (z == 0 || covered.get(local - side)) {
                        quad(x, z, width, 1, base, a, base, c, stone, skirt, DistantMaterial.STONE);
                    }
                    if (z + size == side || covered.get(local + side)) {
                        quad(x, z, width, 2, b, base, d, base, stone, skirt, DistantMaterial.STONE);
                    }
                    if (x == 0 || covered.get(local - 1)) {
                        quad(x, z, width, 3, base, base, a, b, stone, skirt, DistantMaterial.STONE);
                    }
                    if (x + size == side || covered.get(local + 1)) {
                        quad(x, z, width, 4, c, d, base, base, stone, skirt, DistantMaterial.STONE);
                    }
                }
            }
            if (pass == 0) {
                int extra = (length - cut) / 4;
                for (int i = 2; i < 7; i++) starts[i] += extra;
                System.arraycopy(detail.quads(), cut, data, length, detail.quads().length - cut);
                length += detail.quads().length - cut;
            }
        }
        starts[7] = length / 4;
        return new LodMesher.Mesh(Arrays.copyOf(data, length), starts, low, high);
    }

    private static int height(TerrainShapes.Tile tile, int x, int z, byte[] crowns, int corner) {
        return 4 * (TerrainShapes.height(tile.at(x, z)) + (crowns == null ? 0 : crowns[corner]));
    }

    private static TerrainBiomes.Land land(TerrainShapes.Tile tile, VoxelLod.Key key, int side, int biomeStep,
            TerrainBiomes.Land[] palette, int index) {
        var land = palette[index];
        if (land == null) {
            int biomeSide = side / biomeStep;
            int tx = index % biomeSide * biomeStep + biomeStep / 2, tz = index / biomeSide * biomeStep + biomeStep / 2;
            int ground = TerrainShapes.height(tile.at(Math.floorMod(key.x() * side, TerrainShapes.SIDE) + tx,
                Math.floorMod(key.z() * side, TerrainShapes.SIDE) + tz));
            palette[index] = land = tile.biomes().lookup().at((key.x() * side + tx) * 16,
                Math.max(ground, tile.sea()) - 1, (key.z() * side + tz) * 16);
        }
        return land;
    }

    /** How high the forest stands over the ground at each corner of the grid, in blocks. */
    private static byte[] crowns(TerrainShapes.Tile tile, VoxelLod.Key key, int side, int step, int biomeStep,
            TerrainBiomes.Land[] palette) {
        int cells = side / step, biomeSide = side / biomeStep;
        int originX = Math.floorMod(key.x() * side, TerrainShapes.SIDE), originZ = Math.floorMod(key.z() * side, TerrainShapes.SIDE);
        var crowns = new byte[(cells + 1) * (cells + 1)];
        int every = Math.min(biomeSide, Math.max(1, 4 / biomeStep));
        for (int z = 0; z <= cells; z++) {
            for (int x = 0; x <= cells; x++) {
                if (TerrainShapes.height(tile.at(originX + x * step, originZ + z * step)) <= tile.sea()) continue;
                // Every fourth chunk is enough: asking for each of them would take longer than all the rest.
                // The ones large patches ask for, too.
                int px = Math.min(biomeSide / every - 1, x * step / biomeStep / every) * every + every / 2;
                int pz = Math.min(biomeSide / every - 1, z * step / biomeStep / every) * every + every / 2;
                var land = land(tile, key, side, biomeStep, palette, pz * biomeSide + px);
                if (land.ground() != TerrainBiomes.ROCK) crowns[z * (cells + 1) + x] = (byte) land.forest().stand();
            }
        }
        return crowns;
    }

    /** Bit 31 of word 1 selects the height-grid layout. Heights are relative to the dimension floor.
     * The tile uses 14 bits (128 by 128 atlas), leaving room for two nine-bit corner heights. */
    private void quad(int x, int z, int width, int edge, int a, int b, int c, int d, int texture, int tint, int matId) {
        if (length + 4 > data.length) data = Arrays.copyOf(data, data.length * 2);
        data[length++] = x | (a - minY) << 7 | z << 16 | UP << 23;
        data[length++] = (d - minY) | width << 9 | edge << 12 | 15 << 16 | 1 << 24 | DistantMaterial.bits(matId) | 1 << 31;
        data[length++] = texture | (b - minY) << 14 | (c - minY) << 23;
        data[length++] = tint;
    }
}
