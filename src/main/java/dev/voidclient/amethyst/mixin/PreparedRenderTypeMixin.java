package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.voidclient.amethyst.EntityDraws;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets shader packs draw this frame's entities again with their own programs. */
@Mixin(PreparedRenderType.class)
abstract class PreparedRenderTypeMixin {
    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void amethyst$record(StagedVertexBuffer.ExecuteInfo info, RenderPass pass, RenderPipeline pipeline,
            CallbackInfo callback) {
        if (EntityDraws.record((PreparedRenderType) (Object) this, info, pipeline)) {
            callback.cancel();
        }
    }
}
