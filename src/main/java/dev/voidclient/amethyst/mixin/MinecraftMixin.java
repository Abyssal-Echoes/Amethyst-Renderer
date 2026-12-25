package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.GraphicsProfiles;
import dev.voidclient.amethyst.HorizonRenderer;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void amethyst$refreshProfile(CallbackInfo callback) {
        var minecraft = (Minecraft) (Object) this;
        GraphicsProfiles.update(minecraft);
        HorizonRenderer.update(minecraft);
    }
}
