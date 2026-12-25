package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.voidclient.amethyst.HorizonRenderer;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the ground in view from high up. The game leaves out sections more than the render distance above or below
 * the camera, where its fog would hide them. Distant terrain lifts that fog and leaves loaded chunks to the game, so
 * from high enough the ground below the player was missing altogether.
 */
@Mixin(SectionOcclusionGraph.class)
abstract class SectionOcclusionGraphMixin {
    @Shadow public abstract void invalidate();

    @Unique private volatile boolean amethyst$fullHeight;

    @Inject(method = "update", at = @At("HEAD"))
    private void amethyst$followDistantTerrain(CameraRenderState camera, int fps, ChunkLoadingRenderState chunks,
            CallbackInfo callback) {
        boolean fullHeight = HorizonRenderer.running();
        if (fullHeight != amethyst$fullHeight) {
            amethyst$fullHeight = fullHeight;
            invalidate();
        }
    }

    @ModifyExpressionValue(method = "getRelativeFrom", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/util/Mth;abs(I)I"))
    private int amethyst$reachTheGround(int sections) {
        return amethyst$fullHeight ? 0 : sections;
    }
}
