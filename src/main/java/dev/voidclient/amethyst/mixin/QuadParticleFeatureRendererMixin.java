package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voidclient.amethyst.EntityDraws;
import dev.voidclient.amethyst.GameTextures;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hands particles to a shader pack's particle programs. */
@Mixin(QuadParticleFeatureRenderer.class)
abstract class QuadParticleFeatureRendererMixin {
    @Shadow private GpuBufferSlice dynamicTransforms;
    @Unique private static GpuBufferSlice amethyst$transforms;

    @Inject(method = "executeGroup", at = @At("HEAD"))
    private void amethyst$transforms(FeatureFrameContext context, OitStage stage, RenderPass pass, int index,
            List<?> submits, boolean last, CallbackInfo callback) {
        amethyst$transforms = dynamicTransforms;
    }

    @Inject(method = "drawLayers", at = @At("HEAD"), cancellable = true)
    private static void amethyst$record(StagedVertexBuffer buffer, @Coerce Object group, RenderPass pass,
            OitStage stage, CallbackInfo callback) {
        var prepared = (QuadParticleGroupAccessor) group;
        boolean skip = false;
        for (var entry : prepared.amethyst$layers().entrySet()) {
            var texture = prepared.amethyst$textures().get(entry.getKey());
            if (texture == null) {
                continue;
            }
            skip |= EntityDraws.recordParticles(entry.getKey().translucent(), amethyst$transforms,
                buffer.getExecuteInfo(entry.getValue()), GameTextures.view(texture), GameTextures.sampler(texture));
        }
        if (skip && (prepared.amethyst$translucent() || EntityDraws.solidParticlesLate())) {
            callback.cancel();
        }
    }
}
