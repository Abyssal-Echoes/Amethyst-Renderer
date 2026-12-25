package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class FarSurfaceTest {
    private static short[] plain(int y) {
        short[] heights = new short[TerrainShapes.STRIDE * TerrainShapes.STRIDE];
        Arrays.fill(heights, TerrainShapes.sample(y, 0, 0));
        return heights;
    }

    @Test
    void underwaterSquaresMergeButNeverFloodAnIsland() {
        var heights = plain(50);
        for (int z = 13; z < 22; z++) {
            for (int x = 26; x < 42; x++) heights[z * TerrainShapes.STRIDE + x] = TerrainShapes.sample(100, 0, 0);
        }
        var tile = new TerrainShapes.Tile(heights, 63);
        var mesh = new ShapeMesher(-64, 1, 2, 3, 4, 5).add(tile, new VoxelLod.Key(4, 0, 0), 1,
            new BitSet(), LodMesher.empty());
        var wet = new BitSet();
        for (int f = mesh.starts()[6]; f < mesh.starts()[7]; f++) {
            int a = mesh.quads()[4 * f], b = mesh.quads()[4 * f + 1];
            int x = a & 127, z = (a >>> 16) & 127;
            int side = 1 << (b >>> 9 & 7);
            assertTrue(x + side <= 128 && z + side <= 128);
            for (int j = z; j < z + side; j++) {
                for (int i = x; i < x + side; i++) {
                    assertFalse(wet.get(j * 128 + i));
                    wet.set(j * 128 + i);
                }
            }
        }
        assertEquals(128 * 128 - 8 * 15, wet.cardinality());
        assertFalse(wet.get(14 * 128 + 27));
        assertTrue(mesh.count() < 4096);
    }

    @Test
    void adjacentPatchesShareFractionalEdgeHeightsAndKeepPeaks() {
        var elevations = plain(80);
        elevations[4 * 129 + 4] = TerrainShapes.sample(81, 0, 0);
        elevations[2 * 129 + 5] = TerrainShapes.sample(157, 0, 0);
        var tile = new TerrainShapes.Tile(elevations, 63);
        var patches = new FarSurface(tile, 1);
        assertEquals(4, patches.span(0, 0, false));
        assertEquals(1, patches.span(4, 1, false));
        assertEquals(157 * 4, patches.quarterHeight(5, 2));
        for (int z = 0; z <= 4; z++) assertEquals(320 + z, patches.quarterHeight(4, z));
    }

    @Test
    void detailedSamplesSteepTerrainMoreCloselyAndReusesTheExtraSamples() {
        var calls = new AtomicInteger();
        var tile = new TerrainShapes.Tile(plain(70), 63, 1, (x, z) -> {
            calls.incrementAndGet();
            return TerrainShapes.sample(x < 257 ? 68 : 100, 0, 0);
        });
        var grid = new SurfaceLod.Grid();
        var key = new VoxelLod.Key(2, 0, 0);
        grid.sample(key, tile, false);
        assertEquals(65 * 65, calls.get());
        calls.set(0);
        grid.sample(key, tile, true);
        int refined = calls.get();
        assertTrue(refined > 65 * 65 && refined < 70 * 70);
        grid.sample(key, tile, true);
        assertEquals(refined, calls.get());
    }
}
