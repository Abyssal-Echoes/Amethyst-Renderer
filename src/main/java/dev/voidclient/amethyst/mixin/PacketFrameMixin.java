package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.FramePacing;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class PacketFrameMixin {
    @Inject(method = "runTick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void amethyst$beginPackets(boolean advance, CallbackInfo callback) {
        FramePacing.beginPackets();
    }
}
