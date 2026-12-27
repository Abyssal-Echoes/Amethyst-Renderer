package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Leaves out the game's dark screen corners for shader packs with {@code vignette=false}, which draw their own or none. */
@Mixin(Hud.class)
abstract class HudVignetteMixin {
    @Inject(method = "extractVignette", at = @At("HEAD"), cancellable = true)
    private void amethyst$leaveOut(GuiGraphicsExtractor graphics, Entity camera, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("vignette")) callback.cancel();
    }
}
