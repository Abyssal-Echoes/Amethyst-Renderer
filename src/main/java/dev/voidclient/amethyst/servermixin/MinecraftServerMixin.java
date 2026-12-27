package dev.voidclient.amethyst.servermixin;

import dev.voidclient.amethyst.ServerTerrain;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
    @Shadow private int emptyTicks;

    @Inject(method = "tickServer", at = @At("HEAD"))
    private void amethyst$stayAwake(BooleanSupplier hasTime, CallbackInfo callback) {
        if (ServerTerrain.generating((MinecraftServer) (Object) this)) emptyTicks = 0;
    }

    @Inject(method = "tickServer", at = @At("RETURN"))
    private void amethyst$sendTerrain(BooleanSupplier hasTime, CallbackInfo callback) {
        ServerTerrain.tick((MinecraftServer) (Object) this);
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void amethyst$stopTerrain(CallbackInfo callback) {
        ServerTerrain.stop((MinecraftServer) (Object) this);
    }
}
