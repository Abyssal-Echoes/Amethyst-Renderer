package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerTerrainTest {
    private static final int HEIGHT = 64;

    @TempDir
    Path folder;

    @BeforeEach
    void plainStates() {
        Voxelizer.testInfo = id -> Voxelizer.pack(id, 3, 15, 0, false);
    }

    @AfterEach
    void gameStates() {
        Voxelizer.testInfo = null;
    }

    @Test
    void packedTilesComeBackTheSame() throws IOException {
        var random = new Random(1);
        for (int values : new int[] {1, 2, 200, 256, 257, 5000}) {
            var voxels = new int[VoxelData.tileVolume(HEIGHT, 0)];
            for (int i = 0; i < voxels.length; i++) voxels[i] = random.nextInt(values) * 7919;
            assertArrayEquals(voxels, TerrainWire.unpack(TerrainWire.pack(voxels), voxels.length), values + " values");
        }
    }

    @Test
    void damagedTilesAreRefused() {
        var voxels = new int[1024];
        for (int i = 0; i < voxels.length; i++) voxels[i] = i % 9 << 16;
        var good = TerrainWire.pack(voxels);
        assertThrows(IOException.class, () -> TerrainWire.unpack(new byte[3], 1024));
        assertThrows(IOException.class, () -> TerrainWire.unpack(good, 2048));
        assertThrows(IOException.class, () -> TerrainWire.unpack(Arrays.copyOf(good, good.length / 2), 1024));
        var hugePalette = good.clone();
        ByteBuffer.wrap(hugePalette).putInt(Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> TerrainWire.unpack(hugePalette, 1024));
        var random = new Random(2);
        for (int i = 0; i < 2000; i++) {
            var bad = good.clone();
            bad[random.nextInt(bad.length)] = (byte) random.nextInt();
            try {
                assertEquals(1024, TerrainWire.unpack(bad, 1024).length);
            } catch (IOException expected) {
                // Any other exception fails the test.
            }
        }
    }

    @Test
    void messagesComeBackTheSame() throws IOException {
        var offer = new TerrainWire.Offer(1, TerrainWire.OFFERED, 7, 256, -64, 384, "minecraft:overworld");
        var in = TerrainWire.open(TerrainWire.offer(offer));
        assertEquals(TerrainWire.OFFER, in.readByte());
        assertEquals(offer, TerrainWire.readOffer(in));

        var wants = List.of(new TerrainWire.Want(0, -5, 9, 0), new TerrainWire.Want(4, 1 << 20, -3, 0x12345678));
        in = TerrainWire.open(TerrainWire.want(7, wants));
        assertEquals(TerrainWire.WANT, in.readByte());
        assertEquals(7, in.readInt());
        assertEquals(wants, TerrainWire.readWants(in));

        in = TerrainWire.open(TerrainWire.tile(
            new TerrainWire.Tile(7, 2, -1, 4, 99, TerrainWire.DATA, true, new byte[] {1, 2, 3})));
        assertEquals(TerrainWire.TILE, in.readByte());
        var tile = TerrainWire.readTile(in);
        assertEquals(99, tile.hash());
        assertTrue(tile.unfinished());
        assertArrayEquals(new byte[] {1, 2, 3}, tile.data());

        var noLevel = TerrainWire.open(TerrainWire.want(7, List.of(new TerrainWire.Want(9, 0, 0, 0))));
        noLevel.skipBytes(5);
        assertThrows(IOException.class, () -> TerrainWire.readWants(noLevel));
        var most = new ArrayList<TerrainWire.Want>();
        for (int i = 0; i < TerrainWire.MAX_WANTS; i++) most.add(wants.get(0));
        assertTrue(TerrainWire.want(7, most).length < 32767);
    }

    @Test
    void biomeNumbersBecomeThisClients() throws IOException {
        var biomes = new int[256];
        biomes[3] = 8;
        var voxels = new int[] {VoxelData.value(5, 3, 1, 2), VoxelData.value(0, 0, 0, 15), VoxelData.FILL, 0};
        SentTerrain.adopt(voxels, biomes, 100);
        assertArrayEquals(new int[] {VoxelData.value(5, 8, 1, 2), VoxelData.value(0, 0, 0, 15), VoxelData.FILL, 0},
            voxels);
        assertThrows(IOException.class, () -> SentTerrain.adopt(new int[] {VoxelData.value(100, 0, 0, 0)}, biomes, 100));
    }

    /** One level per place, as the renderer splits, and the coarsest everywhere. */
    @Test
    void asksOnceForEachPlace() {
        var tiles = new ArrayList<VoxelLod.Key>();
        double x = -913.5;
        double z = 77.0;
        SentTerrain.wanted(x, z, 128 * 16.0, 2, tiles::add);
        assertEquals(tiles.size(), new HashSet<>(tiles).size());
        var at = new HashSet<>(tiles);
        for (int distance = 0; distance < 126 * 16; distance += 24) {
            int blockX = (int) x - distance;
            int found = 0;
            for (int level = 0; level < VoxelData.LEVELS - 1; level++) {
                if (at.contains(new VoxelLod.Key(level, blockX >> 5 + level, (int) z >> 5 + level))) found++;
            }
            assertTrue(found <= 1, found + " levels at " + distance);
            if (distance < 512) assertTrue(at.contains(new VoxelLod.Key(0, blockX >> 5, (int) z >> 5)));
            assertTrue(at.contains(new VoxelLod.Key(4, blockX >> 9, (int) z >> 9)));
        }
    }

    private static int[] column(int state) {
        var voxels = new int[256 * HEIGHT];
        for (int i = 0; i < voxels.length; i++) {
            voxels[i] = i < 256 * 20 ? VoxelData.value(state, 0, 0, 0) : VoxelData.value(0, 0, 0, 15);
        }
        return voxels;
    }

    private static int[] sentTile(int level, int state) {
        var voxels = new int[VoxelData.tileVolume(HEIGHT, level)];
        int ground = VoxelData.TILE * VoxelData.TILE * (16 >> level);
        for (int i = 0; i < voxels.length; i++) {
            voxels[i] = i < ground ? VoxelData.value(state, 0, 0, 0) : VoxelData.value(0, 0, 0, 15);
        }
        return voxels;
    }

    private static void settle(VoxelStore store) throws Exception {
        for (int i = 0; i < 2; i++) {
            var done = new CountDownLatch(1);
            store.afterStoring(done::countDown);
            assertTrue(done.await(20, TimeUnit.SECONDS));
        }
    }

    /** A chunk the player sees must not wipe the coarse tile a server sent around it. */
    @Test
    void ownChunksAndSentTilesShareACoarseTile() throws Exception {
        var store = new VoxelStore(folder, 0, HEIGHT);
        store.receive(new VoxelStore.Received(2, 0, 0, sentTile(2, 7), 42));
        settle(store);
        assertEquals(42, store.receivedHash(2, 0, 0));
        assertTrue(store.knows(7, 7));
        assertFalse(store.hasChunk(7, 7));

        store.submit(new VoxelStore.Column(0, 0, column(3)));
        settle(store);
        var tile = store.read(2, 0, 0, null);
        assertEquals(3, VoxelData.state(tile[VoxelData.index(0, 0, 0)]));
        assertEquals(3, VoxelData.state(tile[VoxelData.index(3, 3, 3)]));
        assertEquals(7, VoxelData.state(tile[VoxelData.index(4, 0, 0)]));
        assertEquals(7, VoxelData.state(tile[VoxelData.index(31, 0, 31)]));
        // Level 3 was built from the two together.
        assertEquals(7, VoxelData.state(store.read(3, 0, 0, null)[VoxelData.index(15, 0, 15)]));
        store.close();
        assertTrue(store.awaitClosed(20_000));

        var again = new VoxelStore(folder, 0, HEIGHT);
        settle(again);
        assertEquals(42, again.receivedHash(2, 0, 0));
        again.close();
        assertTrue(again.awaitClosed(20_000));
    }

    @Test
    void finerUnitsWaitOnlyForTilesThatExist() throws Exception {
        var store = new VoxelStore(folder, 0, HEIGHT);
        settle(store);
        assertFalse(store.awaits(1, 0, 0));
        store.receive(new VoxelStore.Received(2, 0, 0, sentTile(2, 7), 42));
        settle(store);
        assertTrue(store.awaits(1, 0, 0));
        assertFalse(store.awaits(1, 1, 0));
        assertFalse(store.awaits(2, 0, 0));
        store.receive(new VoxelStore.Received(1, 0, 0, sentTile(1, 7), 43));
        store.empty(1, 1, 0);
        store.empty(1, 0, 1);
        settle(store);
        assertTrue(store.awaits(1, 0, 0));
        store.empty(1, 1, 1);
        assertFalse(store.awaits(1, 0, 0));
        store.close();
        assertTrue(store.awaitClosed(20_000));
    }

    @Test
    void regionTablesGiveChunksAndSaveTimes() throws IOException {
        var tables = ByteBuffer.allocate(8192);
        tables.putInt(4 * 33, 0x201).putInt(4096 + 4 * 33, 1234).putInt(4 * 1023, 0x301);
        var file = folder.resolve("r.-1.2.mca");
        Files.write(file, tables.array());
        assertEquals(List.of(new ServerTerrain.Saved(-31, 65, 1234), new ServerTerrain.Saved(-1, 95, 1)),
            ServerTerrain.chunks(file, -1, 2));
    }

    @Test
    void settingsAreWrittenOnceAndKeptInRange() throws IOException {
        var file = folder.resolve("config/amethyst-server.json");
        assertEquals(256, ServerTerrain.Config.load(file).radiusChunks);
        assertTrue(Files.readString(file).contains("kilobytesPerSecond"));
        Files.writeString(file, "{\"radiusChunks\": 1000000, \"dimensions\": null}");
        var config = ServerTerrain.Config.load(file);
        assertEquals(2048, config.radiusChunks);
        assertTrue(config.enabled && config.dimensions.isEmpty());
        Files.writeString(file, "not json");
        assertEquals(256, ServerTerrain.Config.load(file).radiusChunks);
    }

    @Test
    void generationVisitsEveryChunkOnceNearSquaresFirst() {
        for (int radius : new int[] {1, 31, 32, 33, 70}) {
            for (int center : new int[] {0, 31}) {
                var seen = new HashSet<Long>();
                int last = 0;
                long inside = 0;
                for (long n = 0; n < ServerGeneration.end(radius); n++) {
                    var place = ServerGeneration.place(n);
                    int ring = Math.max(Math.abs(place.x() >> 5), Math.abs(place.z() >> 5));
                    assertTrue(ring == last || ring == last + 1, "place " + n + " is in ring " + ring + " after " + last);
                    assertTrue(seen.add((long) place.x() << 32 | place.z() & 0xffffffffL), "place " + n + " came twice");
                    int dx = place.x() - center;
                    int dz = place.z() - center;
                    if (dx * dx + dz * dz <= radius * radius) inside++;
                    last = ring;
                }
                assertEquals(ServerGeneration.count(radius), inside, "radius " + radius);
            }
        }
        // The far corner of the largest job, where rounding would show first.
        var corner = ServerGeneration.place(ServerGeneration.end(ServerGeneration.MAX_RADIUS) - 1024);
        assertEquals(-64, corner.x() >> 5);
        assertEquals(-63, corner.z() >> 5);
    }
}
