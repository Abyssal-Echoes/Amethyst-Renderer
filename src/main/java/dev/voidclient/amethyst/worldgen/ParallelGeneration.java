package dev.voidclient.amethyst.worldgen;

import dev.voidclient.amethyst.GraphicsProfiles;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;

/**
 * Runs the decoration step of world generation (trees, ores, plants and structure pieces) for many chunks at once.
 * Minecraft runs it for one chunk at a time on a single queue, which also holds up the scheduling of the terrain
 * work that already runs in parallel. Decoration reads and writes only its chunk and the eight around it, so
 * {@link ChunkRegionScheduler} lets chunks at least three apart decorate together. Turned off on the Generation
 * settings page, or for testing with {@code -Damethyst.vanillaGeneration=true}.
 */
public final class ParallelGeneration {
    private static final boolean DISABLED = Boolean.getBoolean("amethyst.vanillaGeneration");
    private static final boolean VANILLA_TERRAIN = Boolean.getBoolean("amethyst.vanillaTerrain");
    private static final Map<ServerLevel, ChunkRegionScheduler> SCHEDULERS = Collections.synchronizedMap(new WeakHashMap<>());

    private ParallelGeneration() {}

    public static boolean enabled() {
        return !DISABLED && GraphicsProfiles.parallelGeneration();
    }

    public static boolean terrainEnabled() {
        return !VANILLA_TERRAIN && enabled();
    }

    /** Runs one chunk's decoration once no chunk in its square is being decorated by another job. */
    public static <T> CompletableFuture<T> decorate(ServerLevel level, int chunkX, int chunkZ, int radius,
            Supplier<CompletableFuture<T>> work) {
        return scheduler(level).submit(chunkX, chunkZ, radius, work);
    }

    static ChunkRegionScheduler scheduler(ServerLevel level) {
        return SCHEDULERS.computeIfAbsent(level, ignored -> new ChunkRegionScheduler(Util.backgroundExecutor()));
    }

    /** For the debug screen: decoration jobs running and waiting in this level, or null while there are none. */
    public static String debugLine(ServerLevel level) {
        var scheduler = SCHEDULERS.get(level);
        if (scheduler == null) return null;
        int running = scheduler.running();
        int waiting = scheduler.waiting();
        if (running + waiting == 0) return null;
        return "Parallel decoration: " + running + " chunks running, " + waiting + " waiting";
    }
}
