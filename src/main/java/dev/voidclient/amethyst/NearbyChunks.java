package dev.voidclient.amethyst;

import dev.voidclient.amethyst.worldgen.QuietThreads;
import dev.voidclient.amethyst.worldgen.ScratchGeneration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

/**
 * Replaces the estimated land around the player by what the world's generator really makes of it: its trees where they
 * will stand, caves, ravines, villages. The chunks exist only for the distant terrain, see {@link ScratchGeneration}.
 */
final class NearbyChunks implements AutoCloseable {
    /** Chunks along one side of the squares made at once, twice as many as the finest units have. */
    private static final int SIDE = 16;
    /**
     * Threads that stay on the slow cores of a processor with two kinds, and leave the others to the game. More were no
     * faster, and the chunks they all hold unfinished made the pauses to clean up memory longer.
     */
    private static final int QUIET = Math.min(4, QuietThreads.slowCores() - 1);
    /**
     * Without slow cores, more than two take the fast ones from the thread that draws: a third one made a fifth more
     * chunks a second and cost a tenth of the frame rate.
     */
    private static final int THREADS = Math.max(0, QUIET) + Math.clamp(Runtime.getRuntime().availableProcessors() / 8, 1, 2);
    private static final AtomicInteger MADE = new AtomicInteger();

    private final ServerLevel level;
    private final VoxelIngest voxels;
    private final SavedTerrainImport saved;
    private final Set<Long> taken = ConcurrentHashMap.newKeySet();
    /** Squares with chunks the save has yet to give, and when to ask for them again. */
    private final Map<Long, Long> later = new HashMap<>();
    private static final long ASK_AGAIN_NANOS = 500_000_000L;
    private volatile boolean closed;
    private volatile int workers;
    private int centerX;
    private int centerZ;
    private int radius;

    NearbyChunks(ServerLevel level, VoxelIngest voxels, SavedTerrainImport saved) {
        this.level = level;
        this.voxels = voxels;
        this.saved = saved;
        for (int i = 0; i < THREADS; i++) {
            int index = i;
            Thread.ofPlatform().name("Amethyst nearby chunks " + i).daemon(true).priority(Thread.MIN_PRIORITY)
                .start(() -> {
                    if (index < QUIET) QuietThreads.settle();
                    run(index);
                });
        }
    }

    /** How far the real land reaches, in chunks. */
    static int radius(int detail) {
        return detail == 0 ? 32 : detail == 1 ? 80 : 128;
    }

    static int made() {
        return MADE.get();
    }

    /** Client thread, every tick. {@code budget} is how many threads may work now. */
    synchronized void update(int x, int z, int radius, int budget) {
        centerX = x;
        centerZ = z;
        this.radius = radius;
        workers = budget;
        notifyAll();
    }

    /** The nearest square with chunks that are still estimated, or null. */
    private synchronized ChunkPos next() {
        long now = System.nanoTime();
        later.entrySet().removeIf(entry -> now - entry.getValue() >= 0 && taken.remove(entry.getKey()));
        ChunkPos best = null;
        long nearest = (long) radius * radius;
        int reach = radius / SIDE + 1;
        int middleX = Math.floorDiv(centerX, SIDE), middleZ = Math.floorDiv(centerZ, SIDE);
        for (int z = middleZ - reach; z <= middleZ + reach; z++) {
            for (int x = middleX - reach; x <= middleX + reach; x++) {
                long dx = x * SIDE + SIDE / 2 - centerX, dz = z * SIDE + SIDE / 2 - centerZ;
                long distance = dx * dx + dz * dz;
                if (distance < nearest && !taken.contains(ChunkPos.pack(x, z))) {
                    nearest = distance;
                    best = new ChunkPos(x, z);
                }
            }
        }
        if (best != null) taken.add(best.pack());
        return best;
    }

    private void run(int index) {
        try {
            while (!closed) {
                ChunkPos square;
                synchronized (this) {
                    square = index < workers ? next() : null;
                    if (square == null) {
                        wait(500L);
                        continue;
                    }
                }
                make(square);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private void make(ChunkPos square) throws InterruptedException {
        int minX = square.x() * SIDE, minZ = square.z() * SIDE;
        // The game loads the chunks right around the player itself, and those already saved are read from the save.
        boolean[] waits = new boolean[1];
        try {
            ScratchGeneration.generate(level, minX, minZ, SIDE, pos -> {
                if (voxels.store.hasChunk(pos.x(), pos.z())) return false;
                boolean own = saved.has(pos);
                waits[0] |= own;
                return !own;
            }, chunk -> {
                // The player may have arrived there meanwhile.
                if (closed || voxels.store.hasChunk(chunk.getPos().x(), chunk.getPos().z())) return;
                voxels.convert(chunk);
                MADE.incrementAndGet();
            }, () -> closed, QUIET > 0);
        } catch (RejectedExecutionException exception) {
            // The game is shutting down.
            close();
        } catch (RuntimeException exception) {
            if (!closed) LoggerFactory.getLogger("Amethyst Renderer").warn("Could not preview the chunks at {}, {}", minX, minZ, exception);
        }
        // Asked again once the save has been read. Asked at once, the threads went around in circles until then.
        if (waits[0]) {
            synchronized (this) {
                later.put(square.pack(), System.nanoTime() + ASK_AGAIN_NANOS);
            }
        }
        while (!closed && voxels.store.pending() > 256) Thread.sleep(20L);
    }

    @Override
    public void close() {
        closed = true;
        synchronized (this) {
            notifyAll();
        }
    }
}
