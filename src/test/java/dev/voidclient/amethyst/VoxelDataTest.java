package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VoxelDataTest {
    @TempDir
    Path folder;

    /** States 1 to 99 are opaque, 100 to 199 plants, 200 a lamp; the rest air. */
    @BeforeEach
    void fakeBlocks() {
        Voxelizer.testInfo = id -> id == 0 ? Voxelizer.pack(0, 0, 0, 0, true)
            : id < 100 ? Voxelizer.pack(id, 3, 15, 0, false)
            : id < 200 ? Voxelizer.pack(id, 1, 0, 0, true)
            : Voxelizer.pack(id, 3, 15, 15, false);
        Voxelizer.install();
    }

    @AfterEach
    void realBlocks() {
        Voxelizer.testInfo = null;
    }

    @Test
    void downsamplingPrefersOpaqueBlocksOverPlants() {
        int childHeight = 2;
        var child = new int[VoxelData.TILE * VoxelData.TILE * childHeight];
        int ground = VoxelData.value(8, 0, 0, 0);
        int flower = VoxelData.value(150, 0, 0, 15);
        for (int i = 0; i < VoxelData.TILE * VoxelData.TILE; i++) {
            child[i] = ground;
            child[VoxelData.TILE * VoxelData.TILE + i] = flower;
        }
        var parent = new int[VoxelData.TILE * VoxelData.TILE];
        VoxelData.downsample(child, childHeight, parent, 1, 0, 0);
        assertEquals(8, VoxelData.state(parent[0]));
    }

    @Test
    void upperCanopySurvivesReductionWhileLoneLeavesAndWaterDoNotReplaceGround() {
        Voxelizer.testInfo = id -> switch (id) {
            case 5 -> Voxelizer.pack(5, 2, 1, 0, true) | Voxelizer.LEAVES;
            case 6 -> Voxelizer.pack(6, 2, 1, 0, true);
            default -> Voxelizer.pack(id, 3, 15, 0, false);
        };
        int side = VoxelData.TILE;
        var child = new int[side * side * 2];
        var parent = new int[side * side];
        int leaf = VoxelData.value(5, 7, 0, 12);
        int ground = VoxelData.value(8, 2, 0, 0);
        Arrays.fill(child, 0, side * side, ground);
        int up = side * side;
        child[up] = leaf;
        child[up + 1] = leaf;
        child[up + 2] = leaf;
        child[up + 4] = child[up + 5] = VoxelData.value(6, 0, 0, 15);
        child[up + 6] = child[up + 7] = leaf;
        child[up + 6 + side] = ground;
        VoxelData.downsample(child, 2, parent, 1, 0, 0);
        assertEquals(leaf, parent[0]);
        assertEquals(ground, parent[1]);
        assertEquals(ground, parent[2]);
        assertEquals(ground, parent[3]);
    }

    @Test
    void blockLightSpreadsFromLampsAndSealedRoomsFill() {
        int height = 16;
        for (boolean open : new boolean[] {true, false}) {
            var voxels = new int[256 * height];
            var emission = new byte[voxels.length];
            int stone = VoxelData.value(1, 0, 0, 0);
            for (int i = 0; i < voxels.length; i++) {
                voxels[i] = stone;
            }
            // A pit from y 2 up, open to the sky or sealed at y 7, with a lamp in its floor.
            int top = open ? height - 1 : 6;
            for (int y = 2; y <= top; y++) {
                for (int z = 2; z < 14; z++) {
                    for (int x = 2; x < 14; x++) {
                        voxels[(y * 16 + z) * 16 + x] = 0;
                    }
                }
            }
            int lamp = (1 * 16 + 8) * 16 + 8;
            voxels[lamp] = VoxelData.value(200, 0, 0, 0);
            emission[lamp] = 15;
            Voxelizer.light(voxels, emission, height, 0);
            int above = voxels[(2 * 16 + 8) * 16 + 8];
            if (open) {
                assertEquals(0, VoxelData.state(above));
                assertEquals(14, VoxelData.block(above));
                assertEquals(15, VoxelData.sky(above));
            } else {
                // Air the sky cannot reach is never seen from far away.
                assertEquals(VoxelData.FILL, above);
            }
        }
    }

    @Test
    void encodingRoundTripsUniformSmallAndWidePalettes() {
        var uniform = new int[4096];
        Arrays.fill(uniform, VoxelData.FILL);
        assertArrayEquals(uniform, VoxelData.decode(VoxelData.encode(uniform)));
        var random = new Random(1);
        var small = new int[8192];
        for (int i = 0; i < small.length; i++) {
            small[i] = VoxelData.value(random.nextInt(40), random.nextInt(3), 0, 0);
        }
        assertArrayEquals(small, VoxelData.decode(VoxelData.encode(small)));
        var wide = new int[8192];
        for (int i = 0; i < wide.length; i++) {
            wide[i] = VoxelData.value(i % 1000 + 1, 0, 0, 0);
        }
        assertArrayEquals(wide, VoxelData.decode(VoxelData.encode(wide)));
    }

    @Test
    void terrainLikeTilesCompressWell() {
        int height = 384;
        var tile = new int[VoxelData.TILE * VoxelData.TILE * height];
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                int surface = 100 + (x + z) % 7;
                for (int y = 0; y < height; y++) {
                    int value = y < surface - 3 ? VoxelData.FILL : y < surface ? VoxelData.value(9, 1, 0, 0)
                        : y == surface ? VoxelData.value(8, 1, 0, 0) : 15;
                    tile[VoxelData.index(x, y, z)] = value;
                }
            }
        }
        int bytes = VoxelData.encode(tile).length;
        assertTrue(bytes < 20_000, "encoded size " + bytes);
    }

    @Test
    void downsamplingKeepsTopsAndLight() {
        int childHeight = 4;
        var child = new int[VoxelData.TILE * VoxelData.TILE * childHeight];
        int grass = VoxelData.value(8, 2, 0, 0);
        int dirt = VoxelData.value(9, 2, 0, 0);
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                child[VoxelData.index(x, 0, z)] = dirt;
                child[VoxelData.index(x, 1, z)] = grass;
                child[VoxelData.index(x, 2, z)] = 14;
                child[VoxelData.index(x, 3, z)] = 15;
            }
        }
        var parent = new int[VoxelData.TILE * VoxelData.TILE * 2];
        VoxelData.downsample(child, childHeight, parent, 2, 1, 0);
        assertEquals(grass, parent[VoxelData.index(16, 0, 0)]);
        assertEquals(15, parent[VoxelData.index(31, 1, 15)]);
        // The other quarter is untouched.
        assertEquals(0, parent[VoxelData.index(0, 0, 0)]);
    }

    @Test
    void lightReachesUnderOverhangsButNotSealedCaves() {
        int height = 32;
        var voxels = new int[256 * height];
        int stone = VoxelData.value(1, 0, 0, 0);
        for (int y = 0; y < 20; y++) {
            for (int i = 0; i < 256; i++) {
                voxels[y * 256 + i] = stone;
            }
        }
        // A sealed cave at y = 5 and an overhang: a roof at y = 25 over x < 8, open below it.
        voxels[5 * 256 + 8 * 16 + 8] = 0;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 8; x++) {
                voxels[25 * 256 + z * 16 + x] = stone;
            }
        }
        Voxelizer.light(voxels, null, height, 0);
        assertEquals(VoxelData.FILL, voxels[5 * 256 + 8 * 16 + 8]);
        assertEquals(15, voxels[30 * 256]);
        int under = voxels[22 * 256 + 3];
        assertTrue(under > 0 && under < 15, "light under the overhang " + under);
    }

    @Test
    void airUnderAFloatingIslandStaysOpenButTallCavesDoNot() {
        int height = 96, sea = 32, stone = VoxelData.value(1, 0, 0, 0);
        var voxels = new int[256 * height];
        // Ground with a hall 20 high, open land from 40 on, and an island over the whole chunk from 70 to 80.
        for (int y = 0; y < height; y++) {
            if (y < 5 || y >= 25 && y < 40 || y >= 70 && y < 80) Arrays.fill(voxels, y * 256, y * 256 + 256, stone);
        }
        voxels[70 * 256 + 100] = 0;
        Voxelizer.light(voxels, null, height, sea);
        assertEquals(VoxelData.FILL, voxels[15 * 256 + 100]);
        assertEquals(1, voxels[70 * 256 + 100]);
        for (int y = 40; y < 70; y++) assertEquals(1, voxels[y * 256 + 100], "air at " + y);
        assertEquals(15, voxels[85 * 256 + 100]);
    }

    @Test
    void hiddenBlocksBecomeFillButSurfacesStay() {
        int height = 16;
        var voxels = new int[256 * height];
        int stone = VoxelData.value(1, 0, 0, 0);
        for (int y = 0; y < 10; y++) {
            for (int i = 0; i < 256; i++) {
                voxels[y * 256 + i] = stone;
            }
        }
        for (int i = 10 * 256; i < voxels.length; i++) {
            voxels[i] = 15;
        }
        Voxelizer.hide(voxels, height);
        assertEquals(stone, voxels[9 * 256 + 8 * 16 + 8]);
        assertEquals(VoxelData.FILL, voxels[4 * 256 + 8 * 16 + 8]);
        // Next to the chunk border only blocks well below the surface are hidden.
        assertEquals(stone, voxels[8 * 256 + 8 * 16]);
        assertEquals(VoxelData.FILL, voxels[3 * 256 + 8 * 16]);
    }

    @Test
    void storeWritesBuildsCoarserLevelsAndReopens() throws Exception {
        int height = 32;
        var store = new VoxelStore(folder, 0, height);
        var column = new int[256 * height];
        for (int y = 0; y < 8; y++) {
            for (int i = 0; i < 256; i++) {
                column[y * 256 + i] = VoxelData.value(3, 0, 0, 0);
            }
        }
        for (int i = 8 * 256; i < column.length; i++) {
            column[i] = 15;
        }
        store.submit(new VoxelStore.Column(5, -3, column));
        waitFor(() -> store.version(4, 0, -1) > 0);
        assertTrue(store.hasChunk(5, -3));
        var tile = store.read(0, 2, -2, null);
        assertEquals(VoxelData.value(3, 0, 0, 0), tile[VoxelData.index(16 + 4, 7, 16 + 4)]);
        assertEquals(15, tile[VoxelData.index(16 + 4, 8, 16 + 4)]);
        var coarse = store.read(1, 1, -1, null);
        assertEquals(VoxelData.value(3, 0, 0, 0), coarse[VoxelData.index(8 + 2, 3, 8 + 2)]);
        // The same chunk again changes nothing, so nothing drawn from it is rebuilt; an edited one does.
        int version = store.version(0, 2, -2);
        store.submit(new VoxelStore.Column(5, -3, column.clone()));
        store.submit(new VoxelStore.Column(9, 9, column.clone()));
        waitFor(() -> store.version(0, 4, 4) > 0);
        waitFor(() -> store.pending() == 0);
        assertEquals(version, store.version(0, 2, -2));
        var edited = column.clone();
        edited[8 * 256 + 4 * 16 + 4] = VoxelData.value(3, 0, 0, 0);
        store.submit(new VoxelStore.Column(5, -3, edited));
        waitFor(() -> store.version(0, 2, -2) == version + 1);
        store.submit(new VoxelStore.Column(5, -3, column));
        waitFor(() -> store.version(0, 2, -2) == version + 2);
        store.close();
        // The worker writes what is left and closes the files before the store is opened again.
        assertTrue(store.awaitClosed(10_000));
        var reopened = new VoxelStore(folder, 0, height);
        waitFor(() -> reopened.version(0, 2, -2) > 0);
        assertTrue(reopened.hasChunk(5, -3));
        assertArrayEquals(tile, reopened.read(0, 2, -2, null));
        reopened.close();
        assertTrue(reopened.awaitClosed(10_000));
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        // Generous, so a busy machine running other tests does not fail it.
        long end = System.nanoTime() + 30_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out");
            }
            Thread.sleep(10);
        }
    }

    @Test
    void editedChunksAreStoredOnceTheyHaveWaited() {
        var edited = new VoxelIngest.Edited();
        var seen = new ArrayList<Long>();
        long wait = VoxelIngest.Edited.WAIT_NANOS;
        edited.add(5, 0);
        edited.add(3, wait / 2);
        // Building on does not put it off.
        edited.add(5, wait - 1);
        edited.drain(4, wait - 1, seen::add);
        assertEquals(List.of(), seen);
        edited.drain(4, wait, seen::add);
        assertEquals(List.of(5L), seen);
        edited.drain(4, wait * 2, seen::add);
        edited.drain(4, wait * 9, seen::add);
        assertEquals(List.of(5L, 3L), seen);
    }

    @Test
    void chunksThatFoundTheQueueFullComeBackOnceInOrder() {
        var missed = new VoxelIngest.Missed();
        for (long position : new long[] {5, 3, 9, 3, 7}) missed.add(position);
        missed.remove(9);
        var seen = new ArrayList<Long>();
        missed.drain(2, seen::add);
        assertEquals(List.of(5L, 3L), seen);
        // One that finds the queue full again waits for the next turn instead of going round in this one.
        missed.drain(-1, seen::add);
        missed.drain(10, seen::add);
        missed.drain(10, seen::add);
        assertEquals(List.of(5L, 3L, 7L), seen);
    }
}
