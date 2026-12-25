package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.worldgen.ScratchGeneration;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Chunks made for the distance must never have the world load, and so save, one of its own. A few mobs look for the
 * structure they spawn in through the world itself; they find empty land.
 */
@Mixin(ServerChunkCache.class)
abstract class ServerChunkCacheMixin {
    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"),
        cancellable = true)
    private void amethyst$leaveTheWorldAlone(int x, int z, ChunkStatus status, boolean load,
            CallbackInfoReturnable<ChunkAccess> callback) {
        if (!ScratchGeneration.onThisThread()) return;
        callback.setReturnValue(load ? ScratchGeneration.nothing((ServerChunkCache) (Object) this, x, z, status) : null);
    }
}
