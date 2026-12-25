package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import dev.voidclient.amethyst.EntityDraws;
import dev.voidclient.amethyst.GameTextures;
import java.util.Map;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Hands particles to a shader pack's particle programs. */
@Mixin(QuadParticleFeatureRenderer.class)
abstract class QuadParticleFeatureRendererMixin {
    @Shadow private GpuBufferSlice dynamicTransforms;

    @WrapOperation(method = "executeGroup", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/feature/QuadParticleFeatureRenderer;drawLayers(Lnet/minecraft/client/renderer/StagedVertexBuffer;Ljava/util/Map;Lcom/mojang/blaze3d/systems/RenderPass;Lnet/minecraft/client/renderer/texture/TextureManager;)V"))
    private void amethyst$record(StagedVertexBuffer buffer, Map<SingleQuadParticle.Layer, StagedVertexBuffer.Draw> layers,
            RenderPass pass, TextureManager textures, Operation<Void> original) {
        boolean skip = false;
        for (var entry : layers.entrySet()) {
            var texture = textures.getTexture(entry.getKey().textureAtlasLocation());
            skip |= EntityDraws.recordParticles(entry.getKey().translucent(), dynamicTransforms,
                buffer.getExecuteInfo(entry.getValue()), GameTextures.view(texture), GameTextures.sampler(texture));
        }
        if (!skip) {
            original.call(buffer, layers, pass, textures);
        }
    }
}
