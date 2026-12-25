package dev.voidclient.amethyst;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongConsumer;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.LoggerFactory;

/** Converts chunks to voxels on background threads and hands them to a {@link VoxelStore}. */
final class VoxelIngest implements AutoCloseable, LodMesher.BiomeLookup {
    private static final ExecutorService WORKERS = Executors.newFixedThreadPool(
        Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 2, 8), runnable ->
        Thread.ofPlatform().name("Amethyst voxelizer").daemon(true).priority(Thread.MIN_PRIORITY).unstarted(runnable));
    /** Chunks waiting to be converted, so a flood of chunks cannot pile up without limit. */
    private static final int MAX_QUEUED = 1024;
    /** Room past that for chunks being unloaded: they cannot be fetched again later. */
    private static final int MAX_UNLOADING = 2048;
    /** Converted columns waiting for the store, at most a few hundred megabytes. */
    private static final int MAX_WAITING_COLUMNS = 512;

    final VoxelStore store;
    private final Level level;
    private final AtomicInteger queued = new AtomicInteger();
    private final Missed missed = new Missed();
    private final Edited edits = new Edited();
    private final AtomicReferenceArray<Biome> resolved = new AtomicReferenceArray<>(256);

    VoxelIngest(String key, Level level) {
        this.level = level;
        // State ids change with the game version and mods, so they are part of the name.
        String name = "voxels-" + TerrainUsage.digest(key + "|" + Block.BLOCK_STATE_REGISTRY.size()
            + "|v" + VoxelData.FORMAT).substring(0, 24);
        var folder = TerrainUsage.folder().resolve(name);
        this.store = new VoxelStore(folder, level.getMinY(), level.getHeight());
        store.seaLevel = level.getSeaLevel();
    }

    int queued() {
        return queued.get() + store.pending();
    }

    boolean busy() {
        return queued() > MAX_QUEUED / 2;
    }

    /**
     * Loaded chunks that found the queue full, to be fetched again once it has room. Joining a server sends every
     * chunk in view at once, more than the queue holds from a render distance of about 16; without this the rest
     * stayed out of the distant terrain until the player had left them behind.
     */
    static final class Missed {
        private final LongLinkedOpenHashSet positions = new LongLinkedOpenHashSet();

        synchronized void add(long position) {
            positions.add(position);
        }

        synchronized void remove(long position) {
            positions.remove(position);
        }

        /** Passes on the oldest positions, at most {@code limit}, and forgets them. */
        void drain(int limit, LongConsumer action) {
            for (int i = 0; i < limit; i++) {
                long position;
                synchronized (this) {
                    if (positions.isEmpty()) {
                        return;
                    }
                    position = positions.removeFirstLong();
                }
                action.accept(position);
            }
        }
    }

    /** Submits chunks that were missed and are still loaded. Client thread, every tick. */
    void retryMissed(ChunkSource chunks) {
        int room = MAX_QUEUED / 2 - queued.get();
        missed.drain(Math.min(room, 64), position -> {
            var chunk = chunks.getChunk(ChunkPos.getX(position), ChunkPos.getZ(position), ChunkStatus.FULL, false);
            // One unloaded since was submitted then.
            if (chunk != null) submit(chunk);
        });
    }

    /**
     * Loaded chunks whose blocks changed, with the time of the first change since they were last converted. The game
     * keeps chunks loaded a little past the render distance, where distant terrain draws them: without this, what a
     * player had just built was gone at the edge of the view until its chunk was unloaded.
     */
    static final class Edited {
        /** Long enough that a working machine or a player building costs little. */
        static final long WAIT_NANOS = 10_000_000_000L;
        private final Long2LongLinkedOpenHashMap since = new Long2LongLinkedOpenHashMap();

        void add(long position, long now) {
            since.putIfAbsent(position, now);
        }

        /** Passes on chunks first changed long enough ago, oldest first, at most {@code limit}. */
        void drain(int limit, long now, LongConsumer action) {
            for (int i = 0; i < limit && !since.isEmpty(); i++) {
                long position = since.firstLongKey();
                if (now - since.get(position) < WAIT_NANOS) return;
                since.removeFirstLong();
                action.accept(position);
            }
        }
    }

    void edited(int chunkX, int chunkZ, long now) {
        edits.add(ChunkPos.pack(chunkX, chunkZ), now);
    }

    /** Client thread, every tick. */
    void submitEdited(ChunkSource chunks, long now) {
        edits.drain(4, now, position -> {
            var chunk = chunks.getChunk(ChunkPos.getX(position), ChunkPos.getZ(position), ChunkStatus.FULL, false);
            // One unloaded since was submitted then.
            if (chunk != null) submit(chunk);
        });
    }

    /** Converts a chunk later. Its sections are read on another thread, as the game's own mesh builders do. */
    void submit(ChunkAccess chunk) {
        submit(chunk, false);
    }

    void submit(ChunkAccess chunk, boolean unloading) {
        long position = ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z());
        if (queued.get() >= (unloading ? MAX_QUEUED + MAX_UNLOADING : MAX_QUEUED)) {
            if (!unloading) missed.add(position);
            return;
        }
        missed.remove(position);
        queued.incrementAndGet();
        WORKERS.execute(() -> {
            try {
                // Each converted column holds a few hundred kilobytes until it is written. Chunks load faster than
                // the store writes them while flying fast, and without a limit the waiting columns filled the heap.
                while (store.pending() >= MAX_WAITING_COLUMNS && store.accepting()) {
                    Thread.sleep(10L);
                }
                // Chunks queued before the world was left are not worth converting.
                if (store.accepting()) convert(chunk);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException exception) {
                LoggerFactory.getLogger("Amethyst Renderer").debug("Could not convert chunk {}", chunk.getPos(), exception);
            } finally {
                queued.decrementAndGet();
            }
        });
    }

    /** Converts a chunk on the calling thread. */
    void convert(ChunkAccess chunk) {
        var voxels = Voxelizer.voxelize(chunk.getSections(), store.worldHeight, store.seaLevel - store.minY, this::number);
        store.submit(new VoxelStore.Column(chunk.getPos().x(), chunk.getPos().z(), voxels));
    }

    private int number(Holder<Biome> biome) {
        return biome.unwrapKey().map(key -> store.biomes.number(key.identifier().toString())).orElse(0);
    }

    @Override
    public Biome biome(int number) {
        var known = resolved.get(number);
        if (known != null) {
            return known;
        }
        var name = store.biomes.name(number);
        if (name == null) {
            return null;
        }
        var biome = level.registryAccess().lookupOrThrow(Registries.BIOME).getValue(Identifier.parse(name));
        if (biome != null) {
            resolved.set(number, biome);
        }
        return biome;
    }

    @Override
    public int kelp(int number) {
        var name = store.biomes.name(number);
        return name == null ? 0 : SeaPlants.density(name);
    }

    @Override
    public void close() {
        store.close();
    }
}
