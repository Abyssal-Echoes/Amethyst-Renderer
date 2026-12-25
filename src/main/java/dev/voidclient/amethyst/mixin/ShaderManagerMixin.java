package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.TerrainSampling;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(ShaderManager.class)
abstract class ShaderManagerMixin {
    @ModifyArg(method = "loadInclude", index = 1, at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/pipeline/ShaderSource$CachedIncludeSource;create(Lnet/minecraft/resources/Identifier;Ljava/lang/String;)Lcom/mojang/renderpearl/api/pipeline/ShaderSource$CachedIncludeSource;"))
    private static String amethyst$optimizeTerrainSampling(Identifier id, String source) {
        return TerrainSampling.optimize(id, source);
    }
}
