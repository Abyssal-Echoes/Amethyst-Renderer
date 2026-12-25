package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SurfaceLodTest {
    @TempDir Path folder;

    private static TerrainShapes.Tile flat(int height) {
        short[] samples = new short[129 * 129];
        Arrays.fill(samples, TerrainShapes.sample(height, 0, 0));
        return new TerrainShapes.Tile(samples, 63);
    }

    private static void finish(TerrainShapes shapes) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!shapes.progress().finished() && System.nanoTime() < end) Thread.sleep(5);
        assertTrue(shapes.progress().finished());
        assertEquals(0, shapes.progress().failed());
    }

    @Test
    void aDistantCacheCanBeReadThenUpgradedWithoutLosingOldFullResolutionFiles() throws Exception {
        var count = new AtomicInteger();
        try (var shapes = new TerrainShapes(folder, 63, (x, z) -> {
            count.incrementAndGet();
            return TerrainShapes.sample(64 + (x & 63) / 16, 0, 0);
        })) {
            shapes.update(0, 0, 400, true, true, 2);
            finish(shapes);
            var west = shapes.tile(-400, 0);
            assertEquals(2, west.pitch());
            assertEquals(65 * 65, west.samples().length);
            assertEquals(65, TerrainShapes.height(west.at(1, 128)));
            assertEquals(64, TerrainShapes.height(west.at(128, 128)));
            assertEquals(1, shapes.tile(0, 0).pitch());
        }
        int expected = count.get();
        try (var shapes = new TerrainShapes(folder, 63, (x, z) -> {
            count.incrementAndGet();
            return TerrainShapes.sample(88, 0, 0);
        })) {
            shapes.update(-400, 40, 8, false, false, 1);
            finish(shapes);
            assertEquals(2, shapes.tile(-400, 40).pitch());
            assertEquals(expected, count.get());
            shapes.update(-400, 40, 8, true, false, 1);
            finish(shapes);
            assertEquals(1, shapes.tile(-400, 40).pitch());
            assertEquals(88, TerrainShapes.height(shapes.tile(-400, 40).at(63, 63)));
            assertEquals(129 * 129 * 2 + 4, Files.size(folder.resolve("-4.0.bin")));
        }
    }

    @Test
    void densityCrossingWorksAboveAndBelowTheStartingLevel() {
        var density = new DensitySampler() {
            public float sampleValue(SamplerContext context, int x, int y, int z) {
                return 71.2F - y;
            }
            public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
                fail("No three-dimensional chunk allocation is necessary");
            }
        };
        assertEquals(72, TerrainShapes.surface(density, null, 0, 0, 45));
        assertEquals(72, TerrainShapes.surface(density, null, 0, 0, 105));
    }

    @Test
    void amplifiedGroundIsFoundAboveAnOverhang() {
        // Land up to 80, open air, then a cliff's top from 110 to 141 leaning over it.
        var density = new DensitySampler() {
            public float sampleValue(SamplerContext context, int x, int y, int z) {
                return y < 95 ? 80.5F - y : Math.min(y - 109.5F, 141.5F - y);
            }
            public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
                fail("No three-dimensional chunk allocation is necessary");
            }
        };
        assertEquals(81, TerrainShapes.surface(density, null, 0, 0, 60));
        assertEquals(142, TerrainShapes.overhang(density, null, 0, 0, 81, 319));
        assertEquals(142, TerrainShapes.overhang(density, null, 0, 0, 142, 319));
        assertEquals(81, TerrainShapes.overhang(density, null, 0, 0, 81, 100));
    }

    @Test
    void groundComesFromTheWorldsOwnFinalDensity() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createWorldLookup();
        var functions = registries.lookupOrThrow(Registries.DENSITY_FUNCTION);
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS);
        var overworld = settings.getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var amplified = settings.getOrThrow(NoiseGeneratorSettings.AMPLIFIED);
        var usual = functions.getOrThrow(
            NoiseRouterData.OVERWORLD_FUNCTIONS.slopedCheese()).value();
        assertSame(usual, TerrainShapes.groundFunction(registries, overworld.value().noiseRouter().finalDensity(), null));
        // A world whose land is made from another function must not be previewed with the game's.
        assertSame(functions.getOrThrow(NoiseRouterData
            .AMPLIFIED_OVERWORLD_FUNCTIONS.slopedCheese()).value(),
            TerrainShapes.groundFunction(registries, amplified.value().noiseRouter().finalDensity(), usual));
    }

    @Test
    void flatSeaMergesIntoOneGroundAndOneWaterQuadWithFourSides() {
        var mesh = new SurfaceLod().add(new SurfaceLod.Grid(), flat(45), new VoxelLod.Key(0, -1, 0),
            new BitSet(), LodMesher.empty(), -64);
        assertArrayEquals(new int[] {0, 0, 1, 2, 3, 4, 5, 6}, mesh.starts());
        assertEquals(63, mesh.maxY());
        assertEquals(19, mesh.minY());
        assertEquals(127, mesh.quads()[1] & 127);
        assertEquals(127, mesh.quads()[1] >> 7 & 511);
        assertEquals(63, ((mesh.quads()[20] >>> 7) & 511) - 64 + 1);
    }

    @Test
    void snowyCliffsAreRockBelowACapOfSnow() {
        short[] cold = new short[129 * 129];
        Arrays.fill(cold, TerrainShapes.sample(80, -1, 0));
        var mesh = new SurfaceLod().add(new SurfaceLod.Grid(), new TerrainShapes.Tile(cold, 63),
            new VoxelLod.Key(0, -1, 0), new BitSet(), LodMesher.empty(), -64);
        int first = mesh.starts()[2], second = first + 1;
        assertEquals(2, mesh.starts()[3] - first);
        int rock = mesh.quads()[first * 4 + 1] >> 7 & 511, snow = mesh.quads()[second * 4 + 1] >> 7 & 511;
        assertEquals(0, snow);
        assertEquals(30, rock);
        assertEquals((mesh.quads()[first * 4] >> 7 & 511) + rock + 1, mesh.quads()[second * 4] >> 7 & 511);
    }

    @Test
    void detailedColumnsNeverGetACoveringRectangleAtAnyLevel() {
        for (int level = 0; level <= 3; level++) {
            var key = new VoxelLod.Key(level, -2, 0);
            var covered = new BitSet();
            covered.set(0);
            int side = 16 >> level;
            int total = 0;
            var mesh = new SurfaceLod().add(new SurfaceLod.Grid(), flat(80), key, covered, LodMesher.empty(), -64);
            for (int f = mesh.starts()[1]; f < mesh.starts()[2]; f++) {
                int a = mesh.quads()[f * 4], b = mesh.quads()[f * 4 + 1];
                assertTrue((a & 127) >= side || (a >> 16 & 127) >= side);
                assertTrue(b >= 0);
                total += ((b & 127) + 1) * ((b >> 7 & 511) + 1);
            }
            assertEquals(128 * 128 - side * side, total);
        }
    }

    @Test
    void wallsAtTheEdgeReachPastADeepRealSeabed() {
        // The distant seabed is flat 12 blocks down; the real one beside it lies at y 0, 64 above the world's floor.
        var mesh = new SurfaceLod().add(new SurfaceLod.Grid(), flat(0), new VoxelLod.Key(0, -1, 0), new BitSet(),
            LodMesher.empty(), -64);
        assertTrue(mesh.starts()[6] > mesh.starts()[2]);
        for (int f = mesh.starts()[2]; f < mesh.starts()[6]; f++) {
            assertTrue((mesh.quads()[f * 4] >> 7 & 511) < 64 - 8);
        }
    }

    @Test
    void repeatedMasksReuseSeededReliefAndCliffsFaceOutwards() {
        var count = new AtomicInteger();
        var tile = new TerrainShapes.Tile(flat(60).samples(), 63, 1, (x, z) -> {
            count.incrementAndGet();
            return TerrainShapes.sample(x < -64 ? 89 : 68, 0, 0);
        });
        var field = new SurfaceLod.Grid();
        var mesher = new SurfaceLod();
        var key = new VoxelLod.Key(0, -1, 0);
        var mesh = mesher.add(field, tile, key, new BitSet(), LodMesher.empty(), -64);
        mesher.add(field, tile, key, new BitSet(), LodMesher.empty(), -64);
        assertEquals(33 * 33, count.get());
        assertTrue(mesh.starts()[6] - mesh.starts()[5] > 1);
        // The unit's edge: a border of grass, then rock.
        assertEquals(2, mesh.starts()[5] - mesh.starts()[4]);
        for (int d = 0; d < 6; d++) {
            for (int f = mesh.starts()[d]; f < mesh.starts()[d + 1]; f++) {
                assertEquals(d, (mesh.quads()[f * 4] >> 23) & 7);
            }
        }
    }

    @Test
    void widerBalancedColumnsRespectChunkBoundariesAndFaceExtents() {
        var key = new VoxelLod.Key(3, -1, 0);
        var covered = new BitSet();
        covered.set(1);
        var mesh = new SurfaceLod().add(new SurfaceLod.Grid(), flat(78), key, covered, LodMesher.empty(), -64, 2);
        int area = 0;
        for (int face = 1; face < 6; face++) {
            for (int f = mesh.starts()[face]; f < mesh.starts()[face + 1]; f++) {
                int a = mesh.quads()[4 * f], b = mesh.quads()[4 * f + 1];
                int x = a & 127, z = (a >> 16) & 127;
                int width = (b & 127) + 1, height = (b >> 7 & 511) + 1;
                assertTrue((face <= 3 ? x : z) + width <= 128);
                if (face == 1) {
                    assertTrue(z + height <= 128);
                    assertTrue(z >= 2 || x >= 4 || x + width <= 2);
                    area += width * height;
                }
                if (face == 3) assertEquals(1, z & 1);
                if (face == 5) assertEquals(1, x & 1);
            }
        }
        assertEquals(128 * 128 - 4, area);
    }

    @Test
    void presetsKeepNearbyVoxelsAndIncreaseHorizonResolution() {
        for (int quality = 0; quality < 3; quality++) {
            assertEquals(-1, ShapeMesher.step(0, 400, quality));
            assertTrue(ShapeMesher.step(2, 1500, quality) < 0);
        }
        assertEquals(-2, ShapeMesher.step(3, 2700, 1));
        assertEquals(-1, ShapeMesher.step(3, 2700, 2));
        assertTrue(ShapeMesher.step(3, 2700, 0) > 0);
        assertEquals(4, ShapeMesher.step(4, 16000, 2));
        assertEquals(8, ShapeMesher.step(4, 16000, 1));
        assertEquals(4, TerrainShapes.pitch(1024L * 1024));
    }
}
