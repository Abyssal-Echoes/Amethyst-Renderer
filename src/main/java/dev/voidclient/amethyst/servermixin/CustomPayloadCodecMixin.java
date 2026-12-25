package dev.voidclient.amethyst.servermixin;

import dev.voidclient.amethyst.TerrainPayload;
import java.util.List;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Adds the distant terrain message to those the game can read, both ways. */
@Mixin({ClientboundCustomPayloadPacket.class, ServerboundCustomPayloadPacket.class})
abstract class CustomPayloadCodecMixin {
    @ModifyArg(method = "<clinit>", index = 1, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;codec(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;"))
    private static List<?> amethyst$addTerrain(List<?> known) {
        return TerrainPayload.with(known);
    }
}
