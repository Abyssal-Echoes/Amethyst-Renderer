package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.shaders.ShaderType;
import dev.voidclient.amethyst.HorizonPipeline;
import dev.voidclient.amethyst.ShaderPacks;
import dev.voidclient.amethyst.TerrainVertices;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.client.renderer.ShaderManager$CompilationCache")
abstract class ShaderConfigsMixin {
    @Shadow
    public abstract String getShaderSource(Identifier id, ShaderType type);

    @Inject(method = "getShaderSource", at = @At("HEAD"), cancellable = true)
    private void amethyst$supplyShader(Identifier id, ShaderType type, CallbackInfoReturnable<String> callback) {
        String source = id.equals(TerrainVertices.SHADER)
            ? TerrainVertices.program(getShaderSource(Identifier.withDefaultNamespace("core/terrain"), type), type)
            : HorizonPipeline.shader(id, type);
        if (source == null) {
            source = ShaderPacks.shader(id, type);
        }
        if (source != null) {
            callback.setReturnValue(source);
        }
    }

    @Inject(method = "getShaderSource", at = @At("RETURN"), cancellable = true)
    private void amethyst$cloudsBehindDistantTerrain(Identifier id, ShaderType type,
            CallbackInfoReturnable<String> callback) {
        if (type == ShaderType.VERTEX && id.getPath().equals("core/rendertype_clouds") && callback.getReturnValue() != null) {
            callback.setReturnValue(HorizonPipeline.clouds(callback.getReturnValue()));
        }
    }
}
