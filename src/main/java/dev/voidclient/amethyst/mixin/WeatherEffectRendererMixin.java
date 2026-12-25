package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voidclient.amethyst.EntityDraws;
import dev.voidclient.amethyst.GameTextures;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hands rain and snow to a shader pack's weather program instead of drawing them the game's way. */
@Mixin(WeatherEffectRenderer.class)
abstract class WeatherEffectRendererMixin {
    @Shadow
    private GpuBuffer vertexBuffer;

    @Inject(method = "renderWeather", at = @At("HEAD"), cancellable = true)
    private void amethyst$record(RenderPass pass, AbstractTexture texture, int first, int count, CallbackInfo callback) {
        if (EntityDraws.recordWeather(GameTextures.view(texture), GameTextures.sampler(texture), vertexBuffer, first, count)) {
            callback.cancel();
        }
    }
}
