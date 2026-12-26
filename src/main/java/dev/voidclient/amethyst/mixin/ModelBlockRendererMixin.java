package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.vertex.QuadInstance;
import dev.voidclient.amethyst.TerrainBrightness;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The game multiplies its corner shading into a quad's color, and then the biome's tint. For terrain, the shading alone
 * also goes into the alpha, which is always opaque there.
 */
@Mixin(ModelBlockRenderer.class)
abstract class ModelBlockRendererMixin implements TerrainBrightness {
    @Shadow @Final private QuadInstance quadInstance;
    @Unique private boolean amethyst$keep;
    @Unique private int amethyst$brightness;

    @Override
    public void amethyst$keepBrightness() {
        amethyst$keep = true;
    }

    @Inject(method = "putQuadWithTint", at = @At("HEAD"))
    private void amethyst$readBrightness(CallbackInfo callback) {
        if (!amethyst$keep) return;
        // Still gray: all channels are the same.
        amethyst$brightness = quadInstance.getColor(0) & 255 | (quadInstance.getColor(1) & 255) << 8
            | (quadInstance.getColor(2) & 255) << 16 | (quadInstance.getColor(3) & 255) << 24;
    }

    @Inject(method = "putQuadWithTint", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/block/BlockQuadOutput;put(FFFLnet/minecraft/client/resources/model/geometry/BakedQuad;Lcom/mojang/blaze3d/vertex/QuadInstance;)V"))
    private void amethyst$writeBrightness(CallbackInfo callback) {
        if (!amethyst$keep) return;
        for (int corner = 0; corner < 4; corner++) {
            quadInstance.setColor(corner, quadInstance.getColor(corner) & 0xffffff
                | (amethyst$brightness >>> 8 * corner & 255) << 24);
        }
    }
}
