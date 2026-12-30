package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.FramePacing;
import java.util.Queue;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Leaves the rest of a burst of packets for the next frame, in the order they came. */
@Mixin(PacketProcessor.class)
abstract class PacketProcessorMixin {
    @Shadow @Final private Queue<?> packetsToBeHandled;

    @Inject(method = "processQueuedPackets", cancellable = true, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/PacketProcessor$ListenerAndPacket;handle()V", shift = At.Shift.AFTER))
    private void amethyst$spread(CallbackInfo callback) {
        if (FramePacing.packetsDone(packetsToBeHandled.isEmpty())) {
            callback.cancel();
        }
    }
}
