package dev.voidclient.amethyst;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fills the distant terrain cache from chunks already saved in a singleplayer world, without loading them into
 * the world. Chunks are read through the server's own storage, so unsaved changes are seen too, and are decoded on
 * a background thread. Nothing in the world is changed.
 */
final class SavedTerrainImport {
    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    /**
     * Reads started per tick at most, so up to 20 times this many chunks a second; the busy checks below slow
     * it down when the server or the voxelizer falls behind.
     */
    private static final int MAX_IN_FLIGHT = 24;
    private static final int MAX_CHECKS_PER_TICK = 512;
    /** No new reads while the server takes longer than this per tick. */
    private static final long BUSY_TICK_NANOS = 30_000_000L;
    private static final AtomicInteger IMPORTED = new AtomicInteger();
    private static final ExecutorService SCANNER = Executors.newSingleThreadExecutor(runnable ->
        Thread.ofPlatform().name("Amethyst saved terrain discovery").daemon(true).priority(Thread.MIN_PRIORITY)
            .unstarted(runnable));
    private static final Logger LOG = LoggerFactory.getLogger("Amethyst Renderer");

    // Only the client tick changes the queue and search request. The scanner can see when its target is obsolete.
    private volatile Window target;
    private Scan scanning;
    private volatile Window scanned;
    private ArrayDeque<ChunkPos> queue = new ArrayDeque<>();
    private final Attempts attempted = new Attempts();
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
    /** Saved chunks found by the last scan that have not been read yet. */
    private final Set<Long> waiting = ConcurrentHashMap.newKeySet();
    private final AtomicInteger failures = new AtomicInteger();
    private volatile boolean closed;

    private record Scan(Window window, CompletableFuture<ArrayDeque<ChunkPos>> result) {}

    /** Search a little past the render radius so moving a few chunks doesn't require another I/O pass. */
    record Window(int x, int z, int radius) {
        private int slack() {
            return Math.clamp(radius / 32, 2, 16);
        }

        static Window around(Window previous, int x, int z, int radius) {
            if (previous != null && previous.radius == radius && distance(x, z, previous.x, previous.z)
                    <= previous.slack()) {
                return previous;
            }
            return new Window(x, z, radius);
        }

        boolean contains(int chunkX, int chunkZ) {
            return distance(chunkX, chunkZ, x, z) <= radius + slack();
        }

        boolean intersectsRegion(int regionX, int regionZ) {
            int minX = regionX * 32;
            int minZ = regionZ * 32;
            return contains(Math.clamp(x, minX, minX + 31), Math.clamp(z, minZ, minZ + 31));
        }
    }

    /** Compact per-region bits cover completed reads while a converted voxel column is still waiting to be saved. */
    static final class Attempts {
        private final HashMap<Long, BitSet> regions = new HashMap<>();

        boolean add(ChunkPos pos) {
            long key = ChunkPos.pack(Math.floorDiv(pos.x(), 32), Math.floorDiv(pos.z(), 32));
            int index = (pos.z() & 31) * 32 + (pos.x() & 31);
            var positions = regions.computeIfAbsent(key, ignored -> new BitSet(1024));
            if (positions.get(index)) {
                return false;
            }
            positions.set(index);
            return true;
        }

        void retain(Window window) {
            regions.keySet().removeIf(key -> !window.intersectsRegion(ChunkPos.getX(key), ChunkPos.getZ(key)));
        }
    }

    /** Whether a chunk's own blocks are still to come from the save, or may be. */
    boolean has(ChunkPos position) {
        return scanned == null || waiting.contains(position.pack());
    }

    static int imported() {
        return IMPORTED.get();
    }

    void close() {
        closed = true;
        target = null;
        queue.clear();
    }

    /** Called every client tick while distant terrain is on in singleplayer. */
    void tick(MinecraftServer server, ServerLevel level, VoxelIngest voxels, int centerX,
            int centerZ, int far) {
        if (closed) {
            return;
        }
        var window = Window.around(target, centerX, centerZ, far);
        if (window != target) {
            target = window;
            attempted.retain(window);
        }
        if (scanning != null && scanning.result().isDone()) {
            if (scanning.window() == target) {
                queue = scanning.result().join();
                waiting.clear();
                for (var position : queue) waiting.add(position.pack());
                scanned = window;
            }
            scanning = null;
        }
        if (server.getAverageTickTimeNanos() > BUSY_TICK_NANOS || voxels.busy()) {
            return;
        }
        if (scanning == null && scanned != window) {
            var folder = DimensionType.getStorageFolder(level.dimension(), server.getWorldPath(LevelResource.ROOT))
                .resolve("region");
            scanning = new Scan(window, CompletableFuture.supplyAsync(
                () -> scan(folder, window, () -> closed || target != window,
                    position -> !voxels.store.hasChunk(position.x(), position.z())), SCANNER)
                .exceptionally(error -> {
                    if (!closed && target == window) LOG.warn("Could not discover saved terrain in {}", folder, error);
                    return new ArrayDeque<>();
                }));
        }
        for (int checked = 0, started = 0; checked < MAX_CHECKS_PER_TICK && started < MAX_IN_FLIGHT
                && inFlight.size() < MAX_IN_FLIGHT; checked++) {
            var position = queue.poll();
            if (position == null) {
                return;
            }
            if (!window.contains(position.x(), position.z()) || voxels.store.hasChunk(position.x(), position.z())
                    || inFlight.contains(position.pack())
                    || !attempted.add(position)) {
                if (!inFlight.contains(position.pack())) waiting.remove(position.pack());
                continue;
            }
            inFlight.add(position.pack());
            started++;
            try {
                level.getChunkSource().chunkMap.read(position)
                    .thenAcceptAsync(tag -> {
                        if (!closed) tag.ifPresent(value -> decode(level, voxels, position, value));
                    }, Util.backgroundExecutor())
                    .whenComplete((ignored, error) -> completed(position, error));
            } catch (RuntimeException error) {
                completed(position, error);
            }
        }
    }

    private void completed(ChunkPos position, Throwable error) {
        inFlight.remove(position.pack());
        waiting.remove(position.pack());
        if (!closed && error != null && failures.getAndIncrement() == 0) {
            LOG.warn("Could not import chunk {}", position, error);
        }
    }

    /** Lists saved chunks within range from the region file headers, nearest first, on the I/O worker. */
    static ArrayDeque<ChunkPos> scan(Path folder, Window window, BooleanSupplier cancelled,
            Predicate<ChunkPos> missing) {
        if (cancelled.getAsBoolean() || !Files.isDirectory(folder)) {
            return new ArrayDeque<>();
        }
        var found = new ArrayList<ChunkPos>();
        try (var files = Files.list(folder)) {
            for (var file : (Iterable<Path>) files::iterator) {
                if (cancelled.getAsBoolean()) {
                    return new ArrayDeque<>();
                }
                var match = REGION.matcher(file.getFileName().toString());
                if (!match.matches()) {
                    continue;
                }
                int regionX;
                int regionZ;
                try {
                    regionX = Integer.parseInt(match.group(1));
                    regionZ = Integer.parseInt(match.group(2));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (!window.intersectsRegion(regionX, regionZ)) {
                    continue;
                }
                for (int index : present(file)) {
                    int chunkX = regionX * 32 + (index & 31);
                    int chunkZ = regionZ * 32 + (index >> 5);
                    if (window.contains(chunkX, chunkZ)) {
                        var position = new ChunkPos(chunkX, chunkZ);
                        if (missing.test(position)) found.add(position);
                    }
                }
            }
        } catch (IOException exception) {
            LOG.warn("Could not list saved terrain in {}", folder, exception);
        }
        if (cancelled.getAsBoolean()) {
            return new ArrayDeque<>();
        }
        found.sort(Comparator.comparingInt(position -> distance(position.x(), position.z(), window.x, window.z)));
        return new ArrayDeque<>(found);
    }

    /** Returns the indexes of chunks that a region file holds, from its location table. */
    static int[] present(Path file) {
        var result = new int[1024];
        int count = 0;
        try (var input = new RandomAccessFile(file.toFile(), "r")) {
            if (input.length() < 4096) {
                return new int[0];
            }
            var header = new byte[4096];
            input.readFully(header);
            for (int i = 0; i < 1024; i++) {
                int entry = ((header[i * 4] & 0xff) << 24) | ((header[i * 4 + 1] & 0xff) << 16)
                    | ((header[i * 4 + 2] & 0xff) << 8) | (header[i * 4 + 3] & 0xff);
                if (entry != 0) {
                    result[count++] = i;
                }
            }
        } catch (IOException exception) {
            return new int[0];
        }
        return Arrays.copyOf(result, count);
    }

    static int distance(int x, int z, int centerX, int centerZ) {
        return Math.max(Math.abs(x - centerX), Math.abs(z - centerZ));
    }

    private void decode(ServerLevel level, VoxelIngest voxels, ChunkPos position, CompoundTag tag) {
        var chunk = SavedChunk.decode(level, position, tag);
        if (closed || chunk == null || voxels.store.hasChunk(position.x(), position.z())) return;
        voxels.convert(chunk);
        IMPORTED.incrementAndGet();
    }
}
