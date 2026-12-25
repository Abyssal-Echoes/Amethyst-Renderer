package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TerrainShapesTest {
    @TempDir Path folder;

    @Test
    void coversCircleNearestFirstAcrossNegativeBoundaries() {
        var order = TerrainShapes.positions(-1, 0, 2048);
        assertEquals(new TerrainShapes.Position(-1, 0), order.getFirst());
        assertTrue(order.contains(new TerrainShapes.Position(-17, 0)));
        assertTrue(order.contains(new TerrainShapes.Position(15, 0)));
        assertFalse(order.contains(new TerrainShapes.Position(15, 15)));
        assertEquals(order.size(), new HashSet<>(order).size());
        long previous = -1;
        for (var p : order) {
            long distance = p.distanceSquared(-1, 0);
            assertTrue(distance >= previous && distance <= 2048L * 2048);
            previous = distance;
        }
    }

    private static TerrainShapes.Progress finish(TerrainShapes shapes) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!shapes.progress().finished() && System.nanoTime() < end) Thread.sleep(5);
        var p = shapes.progress();
        assertTrue(p.finished(), p::toString);
        return p;
    }

    @Test
    void pausedMenuBuildsOnlyWhenRequestedAndReusesVerifiedFiles() throws Exception {
        var count = new AtomicInteger();
        TerrainShapes.Sampler sampler = (x, z) -> {
            count.incrementAndGet();
            return TerrainShapes.sample(64 + x / 16 + z / 16, 0.6F, -0.5F);
        };
        try (var shapes = new TerrainShapes(folder, 63, sampler)) {
            shapes.update(0, 0, 16, false, true, 8);
            assertEquals(0, finish(shapes).ready());
            assertEquals(0, count.get());
            shapes.start(0, 0, 16, true, true);
            var p = finish(shapes);
            assertEquals(4, p.ready());
            assertTrue(p.menu());
            assertFalse(p.pinned());
            var west = shapes.tile(-1, 0).samples();
            var east = shapes.tile(0, 0).samples();
            for (int z = 0; z < TerrainShapes.STRIDE; z++) {
                int row = z * TerrainShapes.STRIDE;
                assertEquals(west[row + TerrainShapes.SIDE], east[row]);
            }
        }
        int samples = TerrainShapes.STRIDE * TerrainShapes.STRIDE;
        assertEquals(4 * samples, count.get());
        assertEquals(4 * (2 * samples + 4), TerrainUsage.size(folder));
        var file = folder.resolve("-1.0.bin");
        byte[] corrupt = Files.readAllBytes(file);
        corrupt[20] ^= 1;
        Files.write(file, corrupt);
        try (var shapes = new TerrainShapes(folder, 63, sampler)) {
            shapes.update(0, 0, 16, false, true, 1);
            assertEquals(3, finish(shapes).ready());
            assertNull(shapes.tile(-1, 0));
            shapes.update(0, 0, 16, true, false, 1);
            assertEquals(4, finish(shapes).ready());
            assertEquals(5 * samples, count.get());
        }
    }

    @Test
    void manualJobKeepsItsCenterUntilCancelled() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var shapes = new TerrainShapes(folder, 63, (x, z) -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            return 0;
        })) {
            shapes.update(12, 12, 32, false, true, 1);
            shapes.start(12, 12, 32, true, true);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            shapes.update(700, 700, 32, false, true, 1);
            assertEquals(12, shapes.progress().x());
            assertEquals("Low priority", shapes.progress().state());
            shapes.start(700, 700, 32, false, false);
            release.countDown();
            assertEquals(0, finish(shapes).ready());
            assertNull(shapes.tile(12, 12));
        } finally {
            release.countDown();
        }
    }

    @Test
    void errorsDoNotCountAsCompletedTerrain() throws Exception {
        try (var shapes = new TerrainShapes(folder, 63, (x, z) -> { throw new IllegalStateException("test"); })) {
            shapes.update(50, 50, 16, true, false, 1);
            var p = finish(shapes);
            assertEquals(0, p.ready());
            assertEquals(1, p.failed());
            assertFalse(p.pinned());
        }
    }

    @Test
    void climatePackingAndSlopedGridPreserveTheFourHeightsAndTile() {
        for (int h = -64; h <= 319; h++) {
            assertEquals(h, TerrainShapes.height(TerrainShapes.sample(h, 1.0F, 1.0F)));
        }
        var values = new short[TerrainShapes.STRIDE * TerrainShapes.STRIDE];
        Arrays.fill(values, TerrainShapes.sample(64, 0, 0));
        values[0] = TerrainShapes.sample(-64, 0, 0);
        values[1] = TerrainShapes.sample(319, 0, 0);
        values[TerrainShapes.STRIDE] = TerrainShapes.sample(201, 0, 0);
        var mesher = new ShapeMesher(-64, 1, 2, 16383, 4, 5);
        var mesh = mesher.add(new TerrainShapes.Tile(values, 63), new VoxelLod.Key(0, 0, 0), 1,
            new BitSet(), LodMesher.empty());
        int[] q = mesh.quads();
        assertEquals(0, q[0] >> 7 & 511);
        assertEquals(265, q[2] >> 14 & 511);
        assertEquals(383, q[2] >>> 23);
        assertEquals(128, q[1] & 511);
        assertEquals(16383, q[2] & 16383);
        assertTrue(q[1] < 0);
        assertEquals(1, mesh.starts()[7] - mesh.starts()[6]);
        assertEquals(5, q[mesh.starts()[6] * 4 + 2] & 16383);
        assertEquals(DistantMaterial.WATER, (q[mesh.starts()[6] * 4 + 1] >>> 26) & 15);
    }

    @Test
    void normalAndDetailedChunksMaskOnlyTheirOwnCells() {
        var covered = new BitSet();
        covered.set(0);
        int[] data = new int[VoxelData.UNIT * VoxelData.UNIT * 2];
        data[16] = VoxelData.FILL;
        data[VoxelData.UNIT * VoxelData.UNIT + 16 * VoxelData.UNIT] = 15;
        LodMesher.markDetailed(data, 2, 0, covered);
        assertEquals(3, covered.cardinality());
        assertTrue(covered.get(1) && covered.get(8));
        var values = new short[TerrainShapes.STRIDE * TerrainShapes.STRIDE];
        Arrays.fill(values, TerrainShapes.sample(42, 0, 0));
        var mesher = new ShapeMesher(-64, 1, 2, 3, 4, 5);
        var mesh = mesher.add(new TerrainShapes.Tile(values, 63), new VoxelLod.Key(0, -1, -1), 4, covered,
            LodMesher.empty());
        assertEquals(61, mesh.starts()[7] - mesh.starts()[6]);
        for (int i = 0; i < mesh.quads().length; i += 4) {
            int a = mesh.quads()[i];
            assertFalse(covered.get((a >> 16 & 127) * 8 + (a & 127)));
        }
    }

    @Test
    void fadeClampsAndShaderPacksUseTheSameGeometryAndCoverage() {
        assertEquals(0.0F, VoxelLod.fade(-1));
        assertEquals(0.5F, VoxelLod.fade(350_000_000L));
        assertEquals(1.0F, VoxelLod.fade(Long.MAX_VALUE));
        for (var mode : List.of(PackTranslator.Mode.DH_TERRAIN, PackTranslator.Mode.DH_WATER,
                PackTranslator.Mode.LOD, PackTranslator.Mode.LOD_WATER)) {
            var p = PackTranslator.translate("void main(){ gl_Position = ftransform(); }",
                "void main(){ gl_FragColor = vec4(1.0); }", "", mode, List.of(), 330);
            assertTrue(p.vertex().contains("amethystShapePosition(Quad"));
            assertTrue(p.fragment().contains("amethystFade(amethystTextureMat"));
        }
    }
}
