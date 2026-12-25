package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.AmethystSettingsScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Video Settings opens Amethyst's screen, which holds all of the game's video options, as Sodium does. */
@Mixin(OptionsScreen.class)
abstract class OptionsScreenMixin {
    @Inject(method = "lambda$init$2", at = @At("HEAD"), cancellable = true, require = 1)
    private void amethyst$openAmethyst(CallbackInfoReturnable<Screen> callback) {
        if (!AmethystSettingsScreen.vanillaVideoSettings()) {
            callback.setReturnValue(new AmethystSettingsScreen((Screen) (Object) this));
        }
    }
}
