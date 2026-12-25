package dev.voidclient.amethyst.servermixin;

import dev.voidclient.amethyst.ServerTerrain;
import dev.voidclient.amethyst.TerrainPayload;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class ServerGamePacketListenerMixin {
    @Shadow public ServerPlayer player;

    @Inject(method = "handleCustomPayload", at = @At("HEAD"), cancellable = true)
    private void amethyst$terrainRequest(ServerboundCustomPayloadPacket packet, CallbackInfo callback) {
        if (packet.payload() instanceof TerrainPayload terrain) {
            ServerTerrain.receive(player, terrain.data());
            callback.cancel();
        }
    }
}
