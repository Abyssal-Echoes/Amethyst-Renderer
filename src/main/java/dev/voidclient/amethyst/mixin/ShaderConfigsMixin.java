package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import dev.voidclient.amethyst.HorizonPipeline;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ShaderManager.Configs.class)
abstract class ShaderConfigsMixin {
    @Inject(method = "getShader", at = @At("HEAD"), cancellable = true)
    private void amethyst$supplyShader(Identifier id, ShaderType type, CallbackInfoReturnable<String> callback) {
        String source = HorizonPipeline.shader(id, type);
        if (source == null) {
            source = ShaderPacks.shader(id, type);
        }
        if (source != null) {
            callback.setReturnValue(source);
        }
    }

    @Inject(method = "getShader", at = @At("RETURN"), cancellable = true)
    private void amethyst$cloudsBehindDistantTerrain(Identifier id, ShaderType type,
            CallbackInfoReturnable<String> callback) {
        if (type == ShaderType.VERTEX && id.getPath().equals("core/clouds") && callback.getReturnValue() != null) {
            callback.setReturnValue(HorizonPipeline.clouds(callback.getReturnValue()));
        }
    }
}
