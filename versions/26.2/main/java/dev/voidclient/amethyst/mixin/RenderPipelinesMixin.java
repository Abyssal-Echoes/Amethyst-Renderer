package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.voidclient.amethyst.HorizonPipeline;
import dev.voidclient.amethyst.TerrainVertices;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderPipelines.class)
abstract class RenderPipelinesMixin {
    @Shadow
    private static RenderPipeline register(RenderPipeline pipeline) {
        throw new AssertionError();
    }

    /** Compiles the pipelines with the game's shaders; {@link ShaderManagerMixin} makes them optional. */
    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void amethyst$registerHorizon(CallbackInfo callback) {
        register(HorizonPipeline.FAR_PIPELINE);
        register(HorizonPipeline.VOXEL_PIPELINE);
        register(HorizonPipeline.VOXEL_CLEAR_PIPELINE);
        for (var pipeline : TerrainVertices.PIPELINES) {
            register(pipeline);
        }
    }
}
