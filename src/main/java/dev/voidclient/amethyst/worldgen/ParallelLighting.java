package dev.voidclient.amethyst.worldgen;

import dev.voidclient.amethyst.mixin.LightEngineAccessor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.lighting.BlockLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightEngine;

/** Shares a single helper across dimensions, with no dependency on the pool running the lighting queue. */
public final class ParallelLighting {
    private static final boolean ENABLED = !Boolean.getBoolean("amethyst.serialLight")
        && Runtime.getRuntime().availableProcessors() >= 4;
    private static final ThreadPoolExecutor HELPER = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
        new LinkedBlockingQueue<>(), Thread.ofPlatform().daemon().name("Amethyst block light").factory());

    private ParallelLighting() {}

    /** Two longs per entry. Leave small edits and any pending checks or removals entirely to vanilla. */
    private static boolean ready(LightEngineAccessor engine, int minimum) {
        return engine.amethyst$increases().size() >= minimum * 2
            && engine.amethyst$checks().isEmpty() && engine.amethyst$decreases().isEmpty();
    }

    public static int propagate(LightEngine<?, ?> block, LightEngine<?, ?> sky) {
        if (!ENABLED || !ParallelGeneration.enabled() || sky == null
                || sky.getClass() != SkyLightEngine.class || block.getClass() != BlockLightEngine.class) return 0;
        var sunlight = (LightEngineAccessor) sky;
        var emitted = (LightEngineAccessor) block;
        if (!ready(sunlight, 128) || !ready(emitted, 8)) return 0;

        // Both light engines have their own storage, work queues and chunk caches. Drain only the independent
        // flood fills. The original lighting task then clears caches, swaps section maps and notifies listeners
        // in normal block-before-sky order. Never let a helper outlive its batch, even on an exception.
        var task = CompletableFuture.supplyAsync(emitted::amethyst$propagate, HELPER);
        int skyCount;
        int blockCount;
        try {
            skyCount = sunlight.amethyst$propagate();
        } finally {
            blockCount = task.join();
        }
        return skyCount + blockCount;
    }
}
