package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.HorizonRenderer;
import dev.voidclient.amethyst.TerrainPayload;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
    @Inject(method = "handleCustomPayload(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)V",
        at = @At("HEAD"), cancellable = true)
    private void amethyst$terrain(CustomPacketPayload payload, CallbackInfo callback) {
        if (payload instanceof TerrainPayload terrain) {
            HorizonRenderer.receiveTerrain(terrain.data());
            callback.cancel();
        }
    }
}
