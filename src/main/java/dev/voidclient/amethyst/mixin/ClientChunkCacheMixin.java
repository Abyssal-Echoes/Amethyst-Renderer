package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.HorizonRenderer;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientChunkCache.class)
abstract class ClientChunkCacheMixin {
    @Shadow @Final private ClientLevel level;

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void amethyst$rememberReceived(int x, int z, ClientboundLevelChunkPacketData data,
            CallbackInfoReturnable<LevelChunk> callback) {
        HorizonRenderer.remember(level, callback.getReturnValue(), false);
    }

    @Inject(method = "drop", at = @At("HEAD"))
    private void amethyst$rememberEdits(ChunkPos pos, CallbackInfo callback) {
        var cache = (ClientChunkCache) (Object) this;
        HorizonRenderer.remember(level, cache.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false), true);
    }
}
