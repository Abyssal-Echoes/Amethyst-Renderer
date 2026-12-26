package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.worldgen.ScratchGeneration;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Chunks made for the distance must never have the world load, and so save, one of its own. A few mobs look for the
 * structure they spawn in through the world itself; they find empty land.
 *
 * <p>Lithium replaces the whole method. Applying after it, and only at the start of the method, works with either.
 */
@Mixin(value = ServerChunkCache.class, priority = 1500)
abstract class ServerChunkCacheMixin {
    @Shadow @Final Thread mainThread;

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"), cancellable = true)
    private void amethyst$leaveTheWorldAlone(int x, int z, ChunkStatus status, boolean load,
            CallbackInfoReturnable<ChunkAccess> callback) {
        // The server's own thread asks all the time and never makes chunks for the distance.
        if (Thread.currentThread() == mainThread || !ScratchGeneration.onThisThread()) return;
        callback.setReturnValue(load ? ScratchGeneration.nothing((ServerChunkCache) (Object) this, x, z, status) : null);
    }
}
