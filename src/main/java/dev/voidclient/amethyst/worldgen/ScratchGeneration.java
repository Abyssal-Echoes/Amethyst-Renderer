package dev.voidclient.amethyst.worldgen;

import dev.voidclient.amethyst.GameWorldgen;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.TracingExecutor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.LoggerFactory;

/**
 * Generates chunks of a world to look at, with the world's own generator, without the world noticing: nothing is
 * loaded, ticketed or saved, and no entities or points of interest reach the level. The chunks are the ones the game
 * itself will make there, but for what depends on the order in which neighbors are decorated.
 */
public final class ScratchGeneration {
    /** How far from its first chunk a structure may reach, as the game assumes. */
    private static final int STRUCTURE_REACH = 8;
    /** Chunks handed to the shared generation threads at once, so they stay free for the game. */
    private static final int AT_ONCE = Math.clamp(Runtime.getRuntime().availableProcessors() / 6, 1, 4);

    /** Runs what it is given at once. */
    public static final TracingExecutor HERE = new TracingExecutor(new AbstractExecutorService() {
        @Override
        public void execute(Runnable command) {
            command.run();
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return false;
        }
    });

    private static final ThreadLocal<Boolean> WORKING = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<Boolean> ALONE = ThreadLocal.withInitial(() -> false);

    private final ServerLevel level;
    private final Long2ObjectOpenHashMap<ProtoChunk> chunks = new Long2ObjectOpenHashMap<>();
    private final BooleanSupplier cancelled;

    private ScratchGeneration(ServerLevel level, BooleanSupplier cancelled) {
        this.level = level;
        this.cancelled = cancelled;
    }

    /**
     * Generates the wanted chunks of a square and hands over each one that is done.
     *
     * @param alone whether the calling thread does all of it, instead of sharing it with the game's own threads
     */
    public static void generate(ServerLevel level, int minX, int minZ, int side, Predicate<ChunkPos> wanted,
            Consumer<ChunkAccess> done, BooleanSupplier cancelled, boolean alone) {
        WORKING.set(true);
        ALONE.set(alone);
        try {
            new ScratchGeneration(level, cancelled).run(minX, minZ, side, wanted, done);
        } finally {
            WORKING.set(false);
            ALONE.set(false);
        }
    }

    /** Whether the calling thread is making chunks for the distance. */
    public static boolean onThisThread() {
        return WORKING.get();
    }

    /** Whether the calling thread does by itself what the generator hands to others. */
    public static boolean alone() {
        return ALONE.get();
    }

    /** Stands in for a chunk of the world that may not be loaded for this. */
    public static ChunkAccess nothing(ServerChunkCache source, int x, int z, ChunkStatus status) {
        if (status == ChunkStatus.FULL) throw new IllegalStateException("No full chunk for the distance at " + x + ", " + z);
        var level = (ServerLevel) source.getLevel();
        var chunk = new ProtoChunk(new ChunkPos(x, z), UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
        chunk.setPersistedStatus(status);
        return chunk;
    }

    private void run(int minX, int minZ, int side, Predicate<ChunkPos> wanted, Consumer<ChunkAccess> done) {
        var targets = new ArrayList<ChunkPos>();
        for (int z = minZ; z < minZ + side; z++) {
            for (int x = minX; x < minX + side; x++) {
                var pos = new ChunkPos(x, z);
                if (wanted.test(pos)) targets.add(pos);
            }
        }
        if (targets.isEmpty()) return;
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        var random = source.randomState();
        var structures = level.structureManager();
        // Decoration reaches one chunk out, the shape of the ground looks at the biomes one farther, and both ask for
        // the structures that reach into their chunk.
        for (var pos : around(targets, 1 + STRUCTURE_REACH)) {
            chunks.put(pos.pack(), new ScratchChunk(pos, level));
        }
        if (level.getServer().getWorldGenSettings().options().generateStructures()) {
            var running = new ArrayList<CompletableFuture<?>>();
            for (var chunk : chunks.values()) {
                if (cancelled.getAsBoolean()) break;
                running.add(GameWorldgen.layOutStructures(level, structures, chunk));
            }
            running.forEach(CompletableFuture::join);
            if (cancelled.getAsBoolean()) return;
        }
        var ground = around(targets, 1);
        for (var pos : ground) {
            var region = new Region(chunk(pos));
            generator.createReferences(region, structures.forWorldGenRegion(region), region.chunk);
        }
        for (var step : GameWorldgen.BIOME_STEPS) {
            inTurn(around(targets, step.reach()), pos -> {
                var region = new Region(chunk(pos));
                return step.work().start(level, structures.forWorldGenRegion(region), region.chunk, this::chunk);
            }, step.reached());
        }
        inTurn(ground, pos -> {
            var region = new Region(chunk(pos));
            var biomes = new ObjectOpenHashSet<Holder<Biome>>();
            for (int z = -1; z <= 1; z++) {
                for (int x = -1; x <= 1; x++) region.getChunk(pos.x() + x, pos.z() + z).collectBiomesInPalette(biomes);
            }
            return GameWorldgen.buildTerrain(generator, region.chunk, random, structures.forWorldGenRegion(region), region,
                biomes);
        }, GameWorldgen.GROUND);
        for (var pos : ground) {
            if (cancelled.getAsBoolean()) return;
            var region = new Region(chunk(pos));
            try {
                generator.applyBiomeDecoration(region, region.chunk, structures.forWorldGenRegion(region));
            } catch (RuntimeException exception) {
                // One feature of a mod that cannot do without a real world costs this chunk its remaining plants.
                LoggerFactory.getLogger("Amethyst Renderer").debug("Could not decorate {}", pos, exception);
            }
        }
        for (var pos : targets) {
            if (cancelled.getAsBoolean()) return;
            done.accept(chunk(pos));
        }
    }

    private ProtoChunk chunk(ChunkPos pos) {
        return chunks.get(pos.pack());
    }

    private interface Step {
        CompletableFuture<ChunkAccess> start(ChunkPos pos);
    }

    /** Runs a step that the generator spreads over its threads for every chunk, only a few of them at once. */
    private void inTurn(Iterable<ChunkPos> positions, Step step, ChunkStatus reached) {
        var running = new ArrayDeque<CompletableFuture<?>>();
        for (var pos : positions) {
            if (cancelled.getAsBoolean()) break;
            running.add(step.start(pos).thenAccept(ignored -> { }));
            if (running.size() >= AT_ONCE) running.poll().join();
        }
        running.forEach(CompletableFuture::join);
        if (cancelled.getAsBoolean()) return;
        for (var pos : positions) chunk(pos).setPersistedStatus(reached);
    }

    /** The chunks no farther than {@code reach} from any of the given ones. */
    private static List<ChunkPos> around(List<ChunkPos> centers, int reach) {
        var seen = new LongOpenHashSet();
        var result = new ArrayList<ChunkPos>();
        for (var center : centers) {
            for (int z = -reach; z <= reach; z++) {
                for (int x = -reach; x <= reach; x++) {
                    var pos = new ChunkPos(center.x() + x, center.z() + z);
                    if (seen.add(pos.pack())) result.add(pos);
                }
            }
        }
        return result;
    }

    /** Only there to give a region its middle chunk. */
    private static final class Middle extends GenerationChunkHolder {
        private final ChunkAccess chunk;

        Middle(ChunkAccess chunk) {
            super(chunk.getPos());
            this.chunk = chunk;
        }

        @Override
        public ChunkAccess getChunkIfPresentUnchecked(ChunkStatus status) {
            return chunk;
        }

        @Override
        protected void addSaveDependency(CompletableFuture<?> dependency) {}

        @Override
        public int getTicketLevel() {
            return 0;
        }

        @Override
        public int getQueueLevel() {
            return 0;
        }
    }

    /** What the generator sees around one chunk. It reads and writes these chunks and nothing of the level's own. */
    private final class Region extends WorldGenRegion {
        final ProtoChunk chunk;

        Region(ProtoChunk chunk) {
            super(level, StaticCache2D.create(chunk.getPos().x(), chunk.getPos().z(), 0, (x, z) -> new Middle(chunk)),
                ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.FEATURES), chunk);
            this.chunk = chunk;
        }

        @Override
        public ChunkAccess getChunk(int x, int z) {
            return getChunk(x, z, ChunkStatus.EMPTY, true);
        }

        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean required) {
            var found = chunks.get(ChunkPos.pack(x, z));
            if (found == null && required) throw new IllegalStateException("No chunk at " + x + ", " + z);
            return found;
        }

        @Override
        public boolean hasChunk(int x, int z) {
            return chunks.containsKey(ChunkPos.pack(x, z));
        }

        /** As the game does it, but without telling the level about new points of interest. */
        @Override
        public boolean setBlock(BlockPos pos, BlockState state, int flags, int limit) {
            if (!ensureCanWrite(pos)) return false;
            var target = getChunk(pos.getX() >> 4, pos.getZ() >> 4);
            var before = target.setBlockState(pos, state, flags);
            if (state.hasBlockEntity()) {
                var tag = new CompoundTag();
                tag.putInt("x", pos.getX());
                tag.putInt("y", pos.getY());
                tag.putInt("z", pos.getZ());
                tag.putString("id", "DUMMY");
                target.setBlockEntityNbt(tag);
            } else if (before != null && before.hasBlockEntity()) {
                target.removeBlockEntity(pos);
            }
            return true;
        }

        @Override
        public boolean addFreshEntity(Entity entity) {
            return false;
        }
    }
}
