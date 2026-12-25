package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.voidclient.amethyst.EntityDraws;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets shader packs draw this frame's entities again with their own programs. */
@Mixin(PreparedRenderType.class)
abstract class PreparedRenderTypeMixin {
    @Shadow @Final private RenderPipeline pipeline;

    @Inject(method = "drawFromBuffer(Lnet/minecraft/client/renderer/StagedVertexBuffer$ExecuteInfo;)V", at = @At("HEAD"),
        cancellable = true)
    private void amethyst$record(StagedVertexBuffer.ExecuteInfo info, CallbackInfo callback) {
        if (EntityDraws.record((PreparedRenderType) (Object) this, info, pipeline)) {
            callback.cancel();
        }
    }
}
