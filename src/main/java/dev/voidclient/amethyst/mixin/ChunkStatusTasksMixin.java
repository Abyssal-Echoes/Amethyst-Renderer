package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.voidclient.amethyst.worldgen.ParallelGeneration;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatusTasks;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Moves chunk decoration off Minecraft's single generation queue so many chunks decorate at once. The step
 * already returns a future, which the generation code waits on as it does for terrain.
 */
@Mixin(ChunkStatusTasks.class)
abstract class ChunkStatusTasksMixin {
    @WrapMethod(method = "generateFeatures")
    private static CompletableFuture<ChunkAccess> amethyst$decorateInParallel(WorldGenContext context, ChunkStep step,
            StaticCache2D<GenerationChunkHolder> chunks, ChunkAccess chunk, Operation<CompletableFuture<ChunkAccess>> original) {
        if (!ParallelGeneration.enabled()) {
            return original.call(context, step, chunks, chunk);
        }
        var pos = chunk.getPos();
        // Decoration may write blocks this far from its chunk and reads no farther (structure starts aside,
        // which no other step changes by then).
        int radius = Math.max(1, step.blockStateWriteRadius());
        return ParallelGeneration.decorate(context.level(), pos.x(), pos.z(), radius,
            () -> original.call(context, step, chunks, chunk));
    }
}
