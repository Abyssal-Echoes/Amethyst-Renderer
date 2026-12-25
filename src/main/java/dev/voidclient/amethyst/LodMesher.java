package dev.voidclient.amethyst;

import java.util.Arrays;
import java.util.BitSet;
import net.minecraft.world.level.biome.Biome;

/**
 * Builds the faces of one unit of voxels with greedy meshing: neighboring faces with the same block, tint and
 * light are merged into one rectangle. Each face is one 16-byte instance that the vertex shader expands into a
 * quad, so a mesh is about a seventh of the size of the game's own block vertices. A face is drawn unless the
 * block next to it covers it completely, or both are the same see-through block such as water or leaves.
 * Faces of see-through blocks go in a list of their own, drawn after the rest with blending. One instance
 * per thread.
 *
 * <p>Instance layout: x, y, z, direction, depth into the block in sixteenths, cut-out and partly-tinted
 * flags; the two extents, the light and a fully-tinted flag; the tile; the tint color.
 */
final class LodMesher {
    static final int QUAD_INTS = 4;
    private static final int UNIT = VoxelData.UNIT;
    private static final int WORDS = UNIT / 64;
    /** The most layers one face can span: 9 bits. Only worlds taller than that ever reach it. */
    private static final int MAX_TALL = 512;
    private static final int[] OPPOSITE = {1, 0, 3, 2, 5, 4};

    /**
     * Opaque instances grouped by face direction, {@code starts[d]} to {@code starts[d + 1]}, then see-through
     * instances from {@code starts[6]} to {@code starts[7]}.
     */
    record Mesh(int[] quads, int[] starts, int minY, int maxY, Ground ground) {
        /** A mesh without ground from chunks. */
        Mesh(int[] quads, int[] starts, int minY, int maxY) {
            this(quads, starts, minY, maxY, null);
        }

        int count() {
            return quads.length / QUAD_INTS;
        }
    }

    interface BiomeLookup {
        Biome biome(int number);

        /** How dense kelp grows in the biome, see {@link SeaPlants#density}. */
        default int kelp(int number) {
            return 0;
        }
    }

    private int[] voxels = new int[0];
    private final boolean[] open = new boolean[UNIT * UNIT];
    /**
     * What each row of voxels along x holds, one bit per voxel and two longs per row: any block, a block that hides
     * every face against it, a block with a face set back from its side, and water. Columns that are open hold none.
     */
    private long[] solid = new long[0];
    private long[] hiding = new long[0];
    private long[] inset = new long[0];
    private long[] water = new long[0];
    /** The cells on the unit's sides through which the outside may be seen, laid out alike. */
    private long[] beside = new long[0];
    private final SightLines sight = new SightLines();
    private final SeaPlants plants = new SeaPlants();
    /** For faces along x: the cells of each slice with a face that may show. */
    private final int[][] cells = new int[UNIT][64];
    private final int[] cellCounts = new int[UNIT];
    private int[] tile;
    private int[] mask = new int[0];
    private int[] out = new int[16384 * QUAD_INTS];
    private int length;
    private int[] clear = new int[1024 * QUAD_INTS];
    /** A small cache of models by state: neighboring voxels repeat the same few states. */
    private final int[] cachedStates = new int[64];
    private final LodModels.Model[] cachedModels = new LodModels.Model[64];
    private int cachedGeneration = -1;
    private int clearLength;
    private int lowest;
    private int highest;
    private int height;
    private int level;
    private int originX;
    private int originZ;
    private int minY;
    private int seaLevel;
    private BiomeLookup biomes;

    /**
     * Builds a unit.
     *
     * @param hidden chunks that the normal terrain draws, {@code chunksPerSide} squared in row order, or empty
     */
    Mesh build(VoxelStore store, int level, int unitX, int unitZ, BitSet hidden, BiomeLookup biomes, BitSet covered) {
        this.level = level;
        this.biomes = biomes;
        minY = store.minY;
        seaLevel = store.seaLevel;
        height = VoxelData.height(store.worldHeight, level);
        int scale = 1 << level;
        originX = unitX * UNIT * scale;
        originZ = unitZ * UNIT * scale;
        int volume = UNIT * UNIT * height;
        if (voxels.length < volume) {
            voxels = new int[volume];
        }
        if (cachedGeneration != LodModels.generation()) {
            cachedGeneration = LodModels.generation();
            Arrays.fill(cachedModels, null);
            plants.textures();
        }
        if (!gather(store, unitX, unitZ, hidden)) {
            return empty();
        }
        if (covered != null) markDetailed(voxels, height, level, covered);
        // The lowest layer with air or something see-through, and the highest with a block, bound where faces can
        // be. Water counts: a sea floor shows through it, and shader packs shade deep water by the floor's depth.
        // Walking whole layers reads memory in order, which matters with columns hundreds of voxels tall.
        int yLow = height;
        for (int y = 0; y < height && yLow == height; y++) {
            int base = y * UNIT * UNIT;
            for (int i = 0; i < UNIT * UNIT; i++) {
                int voxel = voxels[base + i];
                if (!open[i] && (!VoxelData.solid(voxel) || model(VoxelData.state(voxel)).translucent())) {
                    yLow = y;
                    break;
                }
            }
        }
        int yHigh = -1;
        for (int y = height - 1; y >= 0 && yHigh < 0; y--) {
            int base = y * UNIT * UNIT;
            for (int i = 0; i < UNIT * UNIT; i++) {
                if (!open[i] && VoxelData.solid(voxels[base + i])) {
                    yHigh = y;
                    break;
                }
            }
        }
        if (yHigh < 0) {
            return empty();
        }
        yLow = Math.max(0, yLow - 2);
        classify(yLow, yHigh);
        findSides(yLow, yHigh);
        sight.trace(hiding, beside, yHigh - yLow + 1);
        length = 0;
        clearLength = 0;
        // Merging clears the mask behind itself, unless a build failed halfway.
        Arrays.fill(mask, 0);
        lowest = Integer.MAX_VALUE;
        highest = Integer.MIN_VALUE;
        var starts = new int[8];
        for (int direction = 0; direction < 6; direction++) {
            starts[direction] = length / QUAD_INTS;
            mesh(direction, yLow, yHigh);
            if (direction >= 2 && level < SeaPlants.LEVELS) kelp(direction, yLow);
        }
        starts[6] = length / QUAD_INTS;
        starts[7] = (length + clearLength) / QUAD_INTS;
        if (length + clearLength == 0) {
            return empty();
        }
        int minY = store.minY + lowest * scale;
        int maxY = store.minY + (highest + 1) * scale;
        var quads = Arrays.copyOf(out, length + clearLength);
        System.arraycopy(clear, 0, quads, length, clearLength);
        return new Mesh(quads, starts, minY, maxY, ground(yLow, yHigh));
    }

    /** Up to where the unit's ground is solid from below, in {@link Skyline} cells. Below yLow all of it is. */
    private Ground ground(int yLow, int yHigh) {
        int side = UNIT / Skyline.SIDE;
        var heights = new float[Skyline.SIDE * Skyline.SIDE];
        var missing = new boolean[heights.length];
        Arrays.fill(heights, Float.MAX_VALUE);
        int lastState = -1;
        boolean opaque = false;
        for (int z = 0; z < UNIT; z++) {
            for (int x = 0; x < UNIT; x++) {
                int cell = z / side * Skyline.SIDE + x / side;
                if (open[z * UNIT + x]) {
                    missing[cell] = true;
                    continue;
                }
                int y = yLow;
                for (; y <= yHigh && minY + (y << level) < heights[cell]; y++) {
                    int state = VoxelData.state(voxels[(y * UNIT + z) * UNIT + x]);
                    if (state != lastState) {
                        lastState = state;
                        opaque = state == VoxelData.FILL_STATE || VoxelData.opacity.of(state) == 3;
                    }
                    if (!opaque) break;
                }
                heights[cell] = Math.min(heights[cell], minY + (y << level));
            }
        }
        return new Ground(heights, missing);
    }

    /** Heights of {@link Skyline} cells, and which of them have columns that are not known or not drawn. */
    record Ground(float[] heights, boolean[] missing) {}

    static Mesh empty() {
        return new Mesh(new int[0], new int[8], 0, 0);
    }

    /** Copies the unit's tiles into one array. Returns false when none of them holds anything. */
    private boolean gather(VoxelStore store, int unitX, int unitZ, BitSet hidden) {
        boolean any = false;
        int tileVolume = VoxelData.TILE * VoxelData.TILE * height;
        if (tile == null || tile.length != tileVolume) {
            tile = new int[tileVolume];
        }
        for (int tz = 0; tz < VoxelData.UNIT_TILES; tz++) {
            for (int tx = 0; tx < VoxelData.UNIT_TILES; tx++) {
                // Nothing of a tile the game draws whole is needed; reading and unpacking it is a good part of a build.
                if (tileHidden(hidden, tx, tz)) continue;
                var data = store.read(level, unitX * VoxelData.UNIT_TILES + tx, unitZ * VoxelData.UNIT_TILES + tz, tile);
                boolean missing = data == null;
                if (!missing) {
                    tile = data;
                    any = true;
                }
                for (int z = 0; z < VoxelData.TILE; z++) {
                    int rowZ = tz * VoxelData.TILE + z;
                    for (int x = 0; x < VoxelData.TILE; x++) {
                        open[rowZ * UNIT + tx * VoxelData.TILE + x] = missing;
                    }
                    for (int y = 0; y < height; y++) {
                        int target = (y * UNIT + rowZ) * UNIT + tx * VoxelData.TILE;
                        if (missing) {
                            Arrays.fill(voxels, target, target + VoxelData.TILE, 0);
                        } else {
                            System.arraycopy(tile, VoxelData.index(0, y, z), voxels, target, VoxelData.TILE);
                        }
                    }
                }
            }
        }
        if (!hidden.isEmpty()) {
            int chunks = (UNIT << level) >> 4;
            for (int z = 0; z < UNIT; z++) {
                for (int x = 0; x < UNIT; x++) {
                    if (hidden.get(((z << level) >> 4) * chunks + ((x << level) >> 4))) {
                        open[z * UNIT + x] = true;
                    }
                }
            }
        }
        return any;
    }

    private boolean tileHidden(BitSet hidden, int tx, int tz) {
        if (hidden.isEmpty()) return false;
        int side = (VoxelData.TILE << level) >> 4;
        int chunks = side * VoxelData.UNIT_TILES;
        for (int z = tz * side; z < (tz + 1) * side; z++) {
            if (hidden.nextClearBit(z * chunks + tx * side) < z * chunks + (tx + 1) * side) return false;
        }
        return true;
    }

    /**
     * Test the volume we actually meshed. A chunk can already be in the store's index while its coarse tile
     * is still being downsampled. Empty slots are zero throughout, whereas even air in a real column carries
     * sky light at the top. Each level keeps chunk boundaries aligned with voxel boundaries.
     */
    static void markDetailed(int[] data, int height, int level, BitSet covered) {
        int step = 16 >> level;
        int chunks = UNIT / step;
        for (int z = 0; z < chunks; z++) {
            for (int x = 0; x < chunks; x++) {
                int column = (z * UNIT + x) * step;
                for (int y = height - 1; y >= 0; y--) {
                    if (data[column + y * UNIT * UNIT] != 0) {
                        covered.set(z * chunks + x);
                        break;
                    }
                }
            }
        }
    }

    private LodModels.Model model(int state) {
        int slot = (state ^ state >>> 6) & 63;
        var known = cachedModels[slot];
        if (known != null && cachedStates[slot] == state) {
            return known;
        }
        var model = LodModels.model(state);
        cachedStates[slot] = state;
        cachedModels[slot] = model;
        return model;
    }

    /**
     * Returns the face key of a voxel's face in a direction: its state, its biome when the tint depends on it,
     * and the light falling on it. 0 when the face cannot be seen.
     */
    private int key(int x, int y, int z, int dx, int dy, int dz, int direction, int yLow) {
        if (open[z * UNIT + x]) {
            return 0;
        }
        int voxel = voxels[(y * UNIT + z) * UNIT + x];
        if (!VoxelData.solid(voxel)) {
            return 0;
        }
        int state = VoxelData.state(voxel);
        var model = model(state);
        if (model.empty(direction)) {
            return 0;
        }
        boolean flush = model.depths()[direction] == 0;
        int nx = x + dx;
        int ny = y + dy;
        int nz = z + dz;
        int light;
        if (ny < yLow) {
            return 0;
        } else if (ny >= height || nx < 0 || nz < 0 || nx >= UNIT || nz >= UNIT || open[nz * UNIT + nx]) {
            // Water beside unexplored land would show as a wall at the world's edge, a dark dash in the distance.
            // Beside a chunk the game draws, the wall is flush with the block top and would stand above both
            // water surfaces, whose tops sit 2/16 lower.
            if (dy == 0 && model.tint() == LodModels.WATER && nx >= 0 && nz >= 0 && nx < UNIT && nz < UNIT) {
                return 0;
            }
            // Along the unit's edge the neighbor is nearly always more water. Only the top layer keeps its
            // sides, to cover gaps where a coarser neighbor's surface sits at another height.
            if (model.translucent() && model.selfCull() && dy == 0 && y + 1 < height) {
                int above = voxels[((y + 1) * UNIT + z) * UNIT + x];
                if (VoxelData.solid(above) && model(VoxelData.state(above)).canonical() == model.canonical()) {
                    return 0;
                }
            }
            light = unknownLight(y);
        } else {
            int neighbor = voxels[(ny * UNIT + nz) * UNIT + nx];
            // Water next to air on its level is nearly always a chunk that was never generated: its wall would
            // show as a dark dash on the distant sea. Without it, the floor under the water shows instead.
            if (dy == 0 && model.tint() == LodModels.WATER && !VoxelData.solid(neighbor)) {
                return 0;
            }
            if (VoxelData.solid(neighbor)) {
                int other = VoxelData.state(neighbor);
                if (model.selfCull() && model(other).canonical() == model.canonical()) {
                    return 0;
                }
                if (flush && model(other).hides(OPPOSITE[direction])) {
                    return 0;
                }
            }
            // Nothing at all, not even light, is a chunk that is not known. Taken as darkness, it made the last known
            // chunk's side a black wall wherever the land beyond is lower than it. Under the sea it is as dark as the
            // depth makes it: in full light, steps of the sea floor shone through the water as pale dashes.
            light = neighbor == 0 ? unknownLight(y) : flush ? VoxelData.light(neighbor) : VoxelData.light(voxel);
            if (direction == 1 && model.tint() == LodModels.WATER && !VoxelData.solid(neighbor)) {
                // The game lights water by the brighter of its own block and the one above. A block of water takes one
                // level of sky light, and shader packs multiply that up: water of chunks not drawn yet was a dark line.
                int above = VoxelData.light(neighbor);
                light = Math.max(light & 15, above & 15) | Math.max(light >> 4 & 15, above >> 4 & 15) << 4;
            }
        }
        if ((light & 15) == 0 && light >> 4 == 0) {
            light = 1;
        }
        int biome = LodModels.biomeTinted(model) ? VoxelData.biome(voxel) : 0;
        return model.canonical() << 16 | biome << 8 | light;
    }

    /** The sky light a layer has where nothing is known of the place. */
    private int unknownLight(int y) {
        int depth = seaLevel == Integer.MIN_VALUE ? 0 : seaLevel - minY - (y << level);
        return Math.clamp(15 - depth, 1, 15);
    }

    /** The kelp in open water. Chunks are stored without it, as water that no faces would divide. */
    private void kelp(int direction, int yLow) {
        if (seaLevel == Integer.MIN_VALUE) return;
        int top = (seaLevel - 1 - minY) >> level;
        if (top >= height || top <= yLow) return;
        for (int z = 0; z < UNIT; z++) {
            for (int x = 0; x < UNIT; x++) {
                int surface = voxels[(top * UNIT + z) * UNIT + x];
                if (open[z * UNIT + x] || !isWater(surface)) continue;
                int worldX = originX + (x << level), worldZ = originZ + (z << level);
                int tall = plants.height(worldX, worldZ, biomes.kelp(VoxelData.biome(surface)));
                if (tall == 0 || level > 0 && !SeaPlants.faces(worldX, worldZ, direction)) continue;
                int floor = top;
                while (floor > yLow && isWater(voxels[((floor - 1) * UNIT + z) * UNIT + x])) floor--;
                // Not through the surface: the topmost block is water.
                int blocks = Math.min(top - floor, Math.max(1, tall >> level));
                if (floor == yLow || blocks <= 0) continue;
                if (length + QUAD_INTS > out.length) out = Arrays.copyOf(out, out.length * 2);
                plants.strip(out, length, x, floor, z, direction, blocks, unknownLight(floor + blocks / 2),
                    level == 0);
                length += QUAD_INTS;
            }
        }
    }

    private boolean isWater(int voxel) {
        return VoxelData.solid(voxel) && model(VoxelData.state(voxel)).tint() == LodModels.WATER;
    }

    /** Fills the row bits for the layers that are meshed. */
    private void classify(int yLow, int yHigh) {
        int longs = (yHigh - yLow + 1) * UNIT * WORDS;
        if (solid.length < longs) {
            solid = new long[longs];
            hiding = new long[longs];
            inset = new long[longs];
            water = new long[longs];
        }
        int waterLook = -1;
        int lastState = -1;
        int kind = 0;
        int out = 0;
        for (int y = yLow; y <= yHigh; y++) {
            for (int z = 0; z < UNIT; z++) {
                int row = (y * UNIT + z) * UNIT;
                for (int word = 0; word < WORDS; word++, out++) {
                    long some = 0, hides = 0, back = 0, wet = 0;
                    for (int bit = 0; bit < 64; bit++) {
                        int x = word * 64 + bit;
                        int state = VoxelData.state(voxels[row + x]);
                        if (state == 0 || open[z * UNIT + x]) continue;
                        if (state != lastState) {
                            lastState = state;
                            var model = model(state);
                            if (waterLook < 0 && model.tint() == LodModels.WATER && model.selfCull()) {
                                waterLook = model.canonical();
                            }
                            kind = kind(model, waterLook);
                        }
                        long at = 1L << bit;
                        some |= at;
                        if ((kind & 1) != 0) hides |= at;
                        if ((kind & 2) != 0) back |= at;
                        if ((kind & 4) != 0) wet |= at;
                    }
                    solid[out] = some;
                    hiding[out] = hides;
                    inset[out] = back;
                    water[out] = wet;
                }
            }
        }
    }

    /**
     * Marks where a line of sight may start: in columns the game draws, as the camera may be there, and on the unit's
     * sides where a fair amount of sky light reaches, or in air
     * as tall as that under a floating island. Deeper in, what lies next to the unit is most likely the same cave.
     */
    private void findSides(int yLow, int yHigh) {
        int longs = (yHigh - yLow + 1) * UNIT * WORDS;
        if (beside.length < longs) beside = new long[longs];
        Arrays.fill(beside, 0, longs, 0);
        int layers = yHigh - yLow + 1;
        for (int z = 0; z < UNIT; z++) {
            for (int word = 0; word < WORDS; word++) {
                long bits = 0;
                for (int bit = 0; bit < 64; bit++) if (open[z * UNIT + word * 64 + bit]) bits |= 1L << bit;
                for (int layer = 0; bits != 0 && layer < layers; layer++) beside[(layer * UNIT + z) * WORDS + word] = bits;
            }
        }
        int tall = Math.max(2, 16 >> level);
        for (int side = 0; side < 4; side++) {
            for (int i = 0; i < UNIT; i++) {
                int x = side == 0 ? 0 : side == 1 ? UNIT - 1 : i;
                int z = side == 2 ? 0 : side == 3 ? UNIT - 1 : i;
                int run = 0;
                for (int y = yLow; y <= yHigh; y++) {
                    int voxel = voxels[(y * UNIT + z) * UNIT + x];
                    run = VoxelData.solid(voxel) ? 0 : run + 1;
                    if (VoxelData.sky(voxel) >= 8) mark(x, y - yLow, z);
                    if (run < tall) continue;
                    for (int below = run == tall ? tall - 1 : 0; below >= 0; below--) mark(x, y - yLow - below, z);
                }
            }
        }
    }

    private void mark(int x, int layer, int z) {
        beside[(layer * UNIT + z) * WORDS + (x >> 6)] |= 1L << (x & 63);
    }

    private static int kind(LodModels.Model model, int waterLook) {
        int kind = 1;
        for (int face = 0; face < 6; face++) {
            if (!model.hides(face)) kind &= ~1;
            if (model.depths()[face] != 0) kind |= 2;
        }
        return model.selfCull() && model.canonical() == waterLook ? kind | 4 : kind;
    }

    /**
     * The voxels of one word of a row whose face toward a neighbour may show, given the neighbours' bits. Leaves out
     * only faces {@link #key} would find hidden, which is nearly all of them: it runs for the rest alone. Leaves out
     * those no line of sight reaches as well.
     */
    private long candidates(int at, long neighborHiding, long neighborWater, int direction, long neighborSeen) {
        long bits = solid[at] & ~(neighborHiding & ~inset[at]) & ~(neighborWater & water[at]);
        // Faces of see-through blocks may lie inside the block, and show from behind.
        return bits == 0 ? 0 : bits & (neighborSeen | sight.from(direction)[at]
            | ~hiding[at] & sight.from(direction ^ 1)[at]);
    }

    private void mesh(int direction, int yLow, int yHigh) {
        int rows = yHigh - yLow + 1;
        switch (direction) {
            case 0, 1 -> {
                int dy = direction == 0 ? -1 : 1;
                ensureMask(UNIT * UNIT);
                for (int y = direction == 0 ? yLow + 1 : yLow; y <= yHigh; y++) {
                    int first = UNIT, last = -1;
                    for (int z = 0; z < UNIT; z++) {
                        for (int word = 0; word < WORDS; word++) {
                            int at = ((y - yLow) * UNIT + z) * WORDS + word;
                            int beside = at + dy * UNIT * WORDS;
                            boolean inside = y + dy <= yHigh;
                            long bits = candidates(at, inside ? hiding[beside] : 0, inside ? water[beside] : 0,
                                direction, inside ? sight.from(direction)[beside] : -1L);
                            for (; bits != 0; bits &= bits - 1) {
                                int x = word * 64 + Long.numberOfTrailingZeros(bits);
                                int key = key(x, y, z, 0, dy, 0, direction, yLow);
                                if (key != 0) {
                                    mask[z * UNIT + x] = key;
                                    first = Math.min(first, z);
                                    last = z;
                                }
                            }
                        }
                    }
                    merge(direction, UNIT, first, last + 1, y, 0);
                }
            }
            case 2, 3 -> {
                int dz = direction == 2 ? -1 : 1;
                ensureMask(UNIT * rows);
                for (int z = 0; z < UNIT; z++) {
                    boolean inside = z + dz >= 0 && z + dz < UNIT;
                    int first = rows, last = -1;
                    for (int y = 0; y < rows; y++) {
                        for (int word = 0; word < WORDS; word++) {
                            int at = (y * UNIT + z) * WORDS + word;
                            int beside = at + dz * WORDS;
                            long bits = candidates(at, inside ? hiding[beside] : 0, inside ? water[beside] : 0,
                                direction, inside ? sight.from(direction)[beside] : -1L);
                            for (; bits != 0; bits &= bits - 1) {
                                int x = word * 64 + Long.numberOfTrailingZeros(bits);
                                int key = key(x, y + yLow, z, 0, 0, dz, direction, yLow);
                                if (key != 0) {
                                    mask[y * UNIT + x] = key;
                                    first = Math.min(first, y);
                                    last = y;
                                }
                            }
                        }
                    }
                    merge(direction, UNIT, first, last + 1, z, yLow);
                }
            }
            default -> {
                int dx = direction == 4 ? -1 : 1;
                ensureMask(UNIT * rows);
                Arrays.fill(cellCounts, 0);
                for (int row = 0; row < rows * UNIT; row++) {
                    for (int word = 0; word < WORDS; word++) {
                        int at = row * WORDS + word;
                        if (solid[at] == 0) continue;
                        for (long bits = candidates(at, beside(hiding, at, word, dx), beside(water, at, word, dx),
                                direction, beside(sight.from(direction), at, word, dx) | edge(word, dx));
                                bits != 0; bits &= bits - 1) {
                            int x = word * 64 + Long.numberOfTrailingZeros(bits);
                            int count = cellCounts[x]++;
                            if (count == cells[x].length) cells[x] = Arrays.copyOf(cells[x], count * 2);
                            cells[x][count] = row;
                        }
                    }
                }
                for (int x = 0; x < UNIT; x++) {
                    int first = rows, last = -1;
                    for (int i = 0; i < cellCounts[x]; i++) {
                        int row = cells[x][i];
                        int key = key(x, row / UNIT + yLow, row % UNIT, dx, 0, 0, direction, yLow);
                        if (key != 0) {
                            mask[row] = key;
                            first = Math.min(first, row / UNIT);
                            last = row / UNIT;
                        }
                    }
                    merge(direction, UNIT, first, last + 1, x, yLow);
                }
            }
        }
    }

    /** The bits of a row moved so that each voxel sees its neighbour's along x; none past the row's ends. */
    private static long beside(long[] rows, int at, int word, int dx) {
        return dx > 0 ? rows[at] >>> 1 | (word + 1 < WORDS ? rows[at + 1] << 63 : 0)
            : rows[at] << 1 | (word > 0 ? rows[at - 1] >>> 63 : 0);
    }

    /** The voxel at a row's end, whose neighbour lies in another unit. */
    private static long edge(int word, int dx) {
        return dx > 0 ? word == WORDS - 1 ? 1L << 63 : 0 : word == 0 ? 1L : 0;
    }

    private void ensureMask(int size) {
        if (mask.length < size) {
            mask = new int[size];
        }
    }

    /**
     * Greedy merging over the rows of the mask from {@code start} to {@code rows}, each {@code columns} wide. Leaves
     * them zero again.
     */
    private void merge(int direction, int columns, int start, int rows, int slice, int rowOffset) {
        for (int q = start; q < rows; q++) {
            for (int p = 0; p < columns; p++) {
                int key = mask[q * columns + p];
                if (key == 0) {
                    continue;
                }
                int width = 1;
                while (p + width < columns && mask[q * columns + p + width] == key) {
                    width++;
                }
                int tall = 1;
                grow:
                while (q + tall < rows && tall < MAX_TALL) {
                    int row = (q + tall) * columns + p;
                    for (int i = 0; i < width; i++) {
                        if (mask[row + i] != key) {
                            break grow;
                        }
                    }
                    tall++;
                }
                for (int r = 0; r < tall; r++) {
                    Arrays.fill(mask, (q + r) * columns + p, (q + r) * columns + p + width, 0);
                }
                int x;
                int y;
                int z;
                switch (direction) {
                    case 0, 1 -> { x = p; y = slice; z = q; }
                    case 2, 3 -> { x = p; y = q + rowOffset; z = slice; }
                    default -> { x = slice; y = q + rowOffset; z = p; }
                }
                emit(direction, x, y, z, width, tall, key);
            }
        }
    }

    private void emit(int direction, int x, int y, int z, int first, int second, int key) {
        int state = VoxelData.state(key);
        var model = model(state);
        int scale = 1 << level;
        var biome = LodModels.biomeTinted(model) ? biomes.biome(key >>> 8 & 255) : null;
        if (direction >= 2 && level > 0 && model.material() == DistantMaterial.WATER && seaLevel != Integer.MIN_VALUE) {
            // The top layer's side on the unit's edge covers the step to a finer neighbor's surface. At the sea
            // the top below is lowered to the sea, so there is no step, and the side would stand a block above it.
            int top = minY + (y + second) * scale;
            if (top > seaLevel && top - scale < seaLevel) {
                return;
            }
        }
        int tint = LodModels.tintColor(model, biome, originX + x * scale, originZ + z * scale);
        if (direction == 1 && level > 0 && model.material() == DistantMaterial.WATER && seaLevel != Integer.MIN_VALUE) {
            // A coarse cell's water top lies on the cell's top, a block above the sea at the usual sea level: next
            // to finer water that left a slit showing the sea floor, a dark line while flying. Colour bits 28-31
            // lower it to the sea, as for the far surface (HorizonPipeline.amethystShoreOverlap).
            int top = minY + (y + 1) * scale;
            if (top > seaLevel && top - scale < seaLevel) tint |= Math.min(15, top - seaLevel) << 28;
        }
        int flags = model.flags()[direction];
        int light = key & 255;
        int[] target;
        int at;
        if (model.translucent()) {
            if (clearLength + QUAD_INTS > clear.length) {
                clear = Arrays.copyOf(clear, clear.length * 2);
            }
            target = clear;
            at = clearLength;
            clearLength += QUAD_INTS;
        } else {
            if (length + QUAD_INTS > out.length) {
                out = Arrays.copyOf(out, out.length * 2);
            }
            target = out;
            at = length;
            length += QUAD_INTS;
        }
        target[at] = x | (y & 511) << 7 | z << 16 | direction << 23 | model.depths()[direction] << 26
            | ((flags & LodModels.CUTOUT) != 0 ? 1 : 0) << 30 | ((flags & LodModels.TINT_PARTIAL) != 0 ? 1 : 0) << 31;
        target[at + 1] = (first - 1) | (second - 1) << 7 | light << 16
            | ((flags & LodModels.TINT_FULL) != 0 ? 1 : 0) << 24 | DistantMaterial.bits(model.material());
        // The texture number takes 14 bits. Above it, the bits of a height past 511, in taller worlds.
        target[at + 2] = Math.max(0, model.tiles()[direction]) | y >> 9 << 14;
        target[at + 3] = tint;
        int top = direction == 0 ? y : direction == 1 ? y + 1 : y + second;
        int bottom = direction == 1 ? y + 1 : y;
        lowest = Math.min(lowest, bottom);
        highest = Math.max(highest, top - 1);
    }
}
