package dev.voidclient.amethyst.devmixin;

import dev.voidclient.amethyst.DevShots;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class DevMinecraftMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void amethyst$runScript(CallbackInfo callback) {
        DevShots.tick((Minecraft) (Object) this);
    }
}
