package dev.voidclient.amethyst;

import static dev.voidclient.amethyst.TerrainBiomes.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TerrainBiomesTest {
    private static final Land DARK = new Land(GRASS, Forest.DARK, 0x254619, 0x386535, 0x343398);
    private static final Land BEACH = new Land(SAND, Forest.NONE, 0x123456, 0xffffff, 0x42c8ee);
    private static final int CUTOUT = 1 << 30;

    private static TerrainShapes.Tile flat(int y, long seed, Lookup lookup) {
        short[] samples = new short[129 * 129];
        // The old climate heuristic would pick desert even for this forest.
        Arrays.fill(samples, TerrainShapes.sample(y, 1, -1));
        return new TerrainShapes.Tile(samples, 63, 1, null, new TerrainBiomes(seed, lookup));
    }

    private static LodMesher.Mesh surface(TerrainShapes.Tile tile, int level, int quality,
            boolean trees, BitSet covered, SurfaceLod.Grid grid) {
        return new SurfaceLod().add(grid, tile, new VoxelLod.Key(level, -1, 0), covered, LodMesher.empty(),
            -64, level == 3 && quality == 1 || level == 2 && quality == 0 ? 2 : 1, quality, trees);
    }

    private static int canopy(LodMesher.Mesh mesh) {
        int area = 0;
        for (int i = mesh.starts()[1]; i < mesh.starts()[2]; i++) {
            if ((mesh.quads()[4 * i] & CUTOUT) == 0) continue;
            int b = mesh.quads()[4 * i + 1];
            area += ((b & 127) + 1) * ((b >>> 7 & 511) + 1);
        }
        return area;
    }

    @Test void dryClimateAndSeaLevelNeverOverrideTheActualForest() {
        for (int y : new int[]{63, 64, 65, 75}) {
            var tile = flat(y, 91, (x, h, z) -> DARK);
            var grass = surface(tile, 0, 2, false, new BitSet(), new SurfaceLod.Grid());
            assertEquals(DARK.grass(), grass.quads()[3]);
            var trees = surface(tile, 0, 2, true, new BitSet(), new SurfaceLod.Grid());
            int area = canopy(trees);
            assertTrue(area > 128 * 128 * .68 && area < 128 * 128 * .93, "Crown area " + area);
        }
        var beach = surface(flat(64, 91, (x,y,z) -> BEACH), 0, 2, true, new BitSet(), new SurfaceLod.Grid());
        assertEquals(0, canopy(beach));
        assertEquals(0xffffff, beach.quads()[3]);
        assertEquals(DistantMaterial.SAND, (beach.quads()[1] >>> 26) & 15);
        for (int level = 0; level < 4; level++) {
            var flooded = surface(flat(62, 91, (x,y,z) -> DARK), level, 2, true, new BitSet(), new SurfaceLod.Grid());
            assertEquals(0, canopy(flooded));
            // Bits 24 and up hold the water's edges and height correction, not its colour.
            assertEquals(DARK.water(), flooded.quads()[4 * flooded.starts()[6] + 3] & 0xffffff);
        }
    }

    @Test void usesTheWorldsTreeFeaturesAndSpeciesMix() {
        assertEquals(Forest.NONE, vegetation("trees_water"));
        assertEquals(Tree.BIRCH, vegetation("birch_tall").main);
        assertEquals(Tree.CHERRY, vegetation("trees_cherry").main);
        assertEquals(Tree.SPRUCE, vegetation("trees_taiga").main);
        assertEquals(Tree.RED_POPLAR, vegetation("trees_dappled_forest").choose(0));
        assertEquals(Tree.PALE_OAK, vegetation("pale_garden_vegetation").main);
        var dark = vegetation("dark_forest_vegetation");
        assertEquals(Tree.DARK_OAK, dark.choose(40));
        assertEquals(Tree.RED_CAP, dark.choose(5));
        assertEquals(Tree.BIRCH, dark.choose(74));
        assertEquals(Tree.OAK, dark.choose(95));
        assertEquals(GRASS, ground("dark_forest"));
        assertEquals(SAND, ground("beach"));
        assertEquals(RED_SAND, ground("badlands"));
        assertEquals(MUD, ground("mangrove_swamp"));
        assertEquals(SNOW, ground("grove"));
    }

    @Test void boundariesUseWorldCoordinatesAndOnlyResampleWhenNecessary() {
        var calls = new AtomicInteger();
        var tile = flat(65, 7, (x, y, z) -> {
            calls.incrementAndGet();
            assertTrue(x >= -128 && x < 0 && z >= 0 && z < 128);
            assertEquals(64, y);
            return x < -62 ? DARK : BEACH;
        });
        var grid = new SurfaceLod.Grid();
        var mask = new BitSet();
        var fast = surface(tile, 0, 0, true, mask, grid);
        assertEquals(64, calls.get());
        assertEquals(0, canopy(fast));
        calls.set(0);
        surface(tile, 0, 1, true, mask, grid);
        assertEquals(256, calls.get());
        calls.set(0);
        var detailed = surface(tile, 0, 2, false, mask, grid);
        int samples = calls.get();
        assertTrue(samples > 1024 && samples < 2048);
        assertEquals(66, (detailed.quads()[1] & 127) + 1);
        mask.set(0);
        surface(tile, 0, 2, true, mask, grid);
        assertEquals(samples, calls.get());
        var replacement = flat(65, 7, (x,y,z) -> BEACH);
        assertEquals(0, canopy(surface(replacement, 0, 2, true, mask, grid)));
    }

    @Test void presetsReduceGeometryAndTheSameSeedKeepsTheSameTrees() {
        var tile = flat(71, -78, (x,y,z) -> DARK);
        var other = flat(71, 1337, (x,y,z) -> DARK);
        var mask = new BitSet();
        for (int level = 0; level <= 3; level++) {
            var detailed = surface(tile, level, 2, true, mask, new SurfaceLod.Grid());
            var balanced = surface(tile, level, 1, true, mask, new SurfaceLod.Grid());
            var fast = surface(tile, level, 0, true, mask, new SurfaceLod.Grid());
            var off = surface(tile, level, 2, false, mask, new SurfaceLod.Grid());
            assertTrue(canopy(detailed) > 0);
            assertTrue(detailed.count() > balanced.count());
            if (level < 3) assertTrue(balanced.count() > fast.count());
            assertEquals(0, canopy(fast));
            assertEquals(0, canopy(off));
            assertArrayEquals(detailed.quads(), surface(tile, level, 2, true, mask, new SurfaceLod.Grid()).quads());
            assertFalse(Arrays.equals(detailed.quads(), surface(other, level, 2, true, mask, new SurfaceLod.Grid()).quads()));
        }
    }

    @Test void everyFaceIncludingCrownOverhangsStaysOutOfCoveredChunks() {
        for (int level = 0; level <= 3; level++) {
            int chunks = 8 << level;
            var mask = new BitSet();
            for (int i = 0; i < chunks * chunks; i++) if ((i + i / chunks) % 2 == 0) mask.set(i);
            for (int quality = 1; quality <= 2; quality++) {
                var mesh = surface(flat(71, 3, (x,y,z) -> DARK), level, quality, true, mask, new SurfaceLod.Grid());
                for (int dir = 0; dir < 6; dir++) {
                    for (int face = mesh.starts()[dir]; face < mesh.starts()[dir + 1]; face++) {
                        int a = mesh.quads()[face * 4], b = mesh.quads()[face * 4 + 1];
                        assertEquals(dir, a >>> 23 & 7);
                        int x = a & 127, z = a >>> 16 & 127;
                        int dx = dir <= 3 ? b & 127 : 0;
                        int dz = dir <= 1 ? b >>> 7 & 511 : dir >= 4 ? b & 127 : 0;
                        assertTrue(x + dx < 128 && z + dz < 128);
                        for (int v = z; v <= z + dz; v++) for (int u = x; u <= x + dx; u++) {
                            assertFalse(mask.get(((v << level) >> 4) * chunks + ((u << level) >> 4)));
                        }
                    }
                }
            }
        }
    }

    @Test void horizonUsesBiomeMaterialsWithBoundedLookupsAndNoExtraGeometry() {
        var count = new AtomicInteger();
        var tile = flat(65, 8, (x,y,z) -> { count.incrementAndGet(); return DARK; });
        var key = new VoxelLod.Key(4, -1, 0);
        var mesher = new ShapeMesher(-64, 1, 2, 3, 4, 5);
        var forest = mesher.add(tile, key, 1, new BitSet(), LodMesher.empty(), 2, true);
        assertTrue(count.get() > 0 && count.get() <= 1024);
        var bare = mesher.add(tile, key, 1, new BitSet(), LodMesher.empty(), 2, false);
        assertEquals(bare.count(), forest.count());
        assertEquals(1, forest.quads()[2] & 16383);
        assertEquals(DistantMaterial.GRASS, (forest.quads()[1] >>> 26) & 15);
        var beach = mesher.add(flat(65, 8, (x,y,z) -> BEACH), key, 1, new BitSet(), LodMesher.empty(), 2, false);
        assertEquals(DistantMaterial.SAND, (beach.quads()[1] >>> 26) & 15);
        assertNotEquals(bare.quads()[3], forest.quads()[3]);
    }
}
