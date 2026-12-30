package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Remembers the transform and projection buffers the world's terrain was drawn with, so shader pack programs can
 * draw the same terrain again at exactly the same depth.
 */
@Mixin(ChunkSectionsToRender.class)
abstract class ChunkSectionsToRenderMixin {
    @Shadow @Final private GpuBufferSlice terrainTransformUBO;

    @Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
    private void amethyst$captureTransforms(ChunkSectionLayerGroup group,
            RenderPass pass, GpuSampler sampler,
            GpuTextureView texture, boolean flag, CallbackInfo callback) {
        ShaderPacks.captureTerrainTransforms(terrainTransformUBO, RenderSystem.getProjectionMatrixBuffer());
        // A shader pack with its own water program draws translucent terrain itself, after the opaque world.
        if (group == ChunkSectionLayerGroup.TRANSLUCENT && ShaderPacks.drawsWater()) {
            callback.cancel();
        }
        // Likewise its terrain program draws the opaque terrain, writing its own depth.
        if (group == ChunkSectionLayerGroup.OPAQUE && ShaderPacks.drawsTerrain()) {
            callback.cancel();
        }
    }

    // 26.3+ has a separate improved transparency draw path. Like renderGroup,
    // the pack replaces these layers only when its water program is active.
    @Inject(method = "renderOit", at = @At("HEAD"), cancellable = true, require = 1)
    private void amethyst$skipPackOit(CallbackInfo callback) {
        if (ShaderPacks.drawsWater()) callback.cancel();
    }

}
