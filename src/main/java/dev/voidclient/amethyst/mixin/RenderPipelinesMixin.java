package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.voidclient.amethyst.HorizonPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderPipelines.class)
abstract class RenderPipelinesMixin {
    @Shadow
    private static RenderPipeline registerOptional(RenderPipeline pipeline) {
        throw new AssertionError();
    }

    /** Compiles the pipeline with the game's shaders. A failed optional pipeline only logs a warning. */
    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void amethyst$registerHorizon(CallbackInfo callback) {
        registerOptional(HorizonPipeline.FAR_PIPELINE);
        registerOptional(HorizonPipeline.VOXEL_PIPELINE);
        registerOptional(HorizonPipeline.VOXEL_CLEAR_PIPELINE);
    }
}
