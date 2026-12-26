package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.voidclient.amethyst.TerrainBatches;
import dev.voidclient.amethyst.TerrainBrightness;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Only terrain keeps its brightness in the alpha: its meshes are marked before anything draws them. */
@Mixin(SectionCompiler.class)
abstract class SectionCompilerMixin {
    @ModifyExpressionValue(method = "compile", at = @At(value = "NEW",
        target = "net/minecraft/client/renderer/block/ModelBlockRenderer"))
    private ModelBlockRenderer amethyst$keepBrightness(ModelBlockRenderer renderer) {
        if (TerrainBatches.isVulkan()) ((TerrainBrightness) renderer).amethyst$keepBrightness();
        return renderer;
    }
}
