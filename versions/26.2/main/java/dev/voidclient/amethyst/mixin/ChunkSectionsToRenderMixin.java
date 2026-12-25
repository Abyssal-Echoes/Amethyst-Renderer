package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import dev.voidclient.amethyst.GpuTimings;
import dev.voidclient.amethyst.GpuTimings.Mark;
import dev.voidclient.amethyst.SectionDraws;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws Amethyst's batches where the game draws its sections, and remembers the transform and projection buffers, so
 * shader pack programs can draw the same terrain again at exactly the same depth.
 */
@Mixin(ChunkSectionsToRender.class)
abstract class ChunkSectionsToRenderMixin {
    @Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
    private void amethyst$drawBatches(ChunkSectionLayerGroup group, GpuSampler sampler, CallbackInfo callback) {
        var frame = SectionDraws.frame;
        if (frame == null) {
            return;
        }
        callback.cancel();
        boolean solid = group == ChunkSectionLayerGroup.OPAQUE;
        ShaderPacks.captureTerrainTransforms(frame.transform(), RenderSystem.getProjectionMatrixBuffer());
        if (solid) {
            GpuTimings.mark(Mark.TERRAIN_START);
        }
        // A shader pack with programs for them draws solid terrain and water itself, after the opaque world.
        if (!(solid ? ShaderPacks.drawsTerrain() : ShaderPacks.drawsWater())) {
            frame.draw(group, sampler);
        }
        if (solid && SectionDraws.afterSolid != null) {
            SectionDraws.afterSolid.run();
        }
    }
}
