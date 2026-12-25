package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.ShaderShortcuts;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class ShaderKeyMixin {
    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void amethyst$shaderKey(long window, int action, KeyEvent event, CallbackInfo callback) {
        var client = Minecraft.getInstance();
        if (window == client.getWindow().handle() && ShaderShortcuts.handle(client, action, event)) callback.cancel();
    }
}
