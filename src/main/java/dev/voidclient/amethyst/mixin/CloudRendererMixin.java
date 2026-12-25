package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.voidclient.amethyst.EntityDraws;
import dev.voidclient.amethyst.HorizonRenderer;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hides the game's clouds when the shader pack turns them off or its cloud program draws nothing, and hands the
 * cloud draw to the pack's gbuffers_clouds when it has one.
 */
@Mixin(CloudRenderer.class)
abstract class CloudRendererMixin {
    @Shadow
    @Final
    private MappableRingBuffer ubo;
    @Shadow
    private MappableRingBuffer utb;
    @Shadow
    private int quadCount;

    /** The cloud offset leaves a number unused in its buffer: it tells the shader how far real terrain reaches. */
    @WrapOperation(method = "prepare(ILnet/minecraft/client/CloudStatus;FILnet/minecraft/world/phys/Vec3;JF)V",
        at = @At(value = "INVOKE", ordinal = 0,
            target = "Lcom/mojang/blaze3d/buffers/Std140Builder;putVec3(FFF)Lcom/mojang/blaze3d/buffers/Std140Builder;"))
    private Std140Builder amethyst$addReach(Std140Builder builder, float x, float y, float z,
            Operation<Std140Builder> original) {
        return builder.putVec4(x, y, z, HorizonRenderer.cloudReach());
    }

    @Inject(method = {"render(Lnet/minecraft/client/CloudStatus;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
        "renderOit"}, at = @At("HEAD"), cancellable = true, require = 1)
    private void amethyst$hide(CallbackInfo callback) {
        if (ShaderPacks.hidesClouds()) {
            callback.cancel();
        }
    }

    @Inject(method = "render(Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)V",
        at = @At("HEAD"), cancellable = true, require = 1)
    private void amethyst$record(RenderPass pass, RenderPipeline pipeline, CallbackInfo callback) {
        if (utb != null && EntityDraws.recordClouds(ubo.currentBuffer(), utb.currentBuffer(), quadCount)) {
            callback.cancel();
        }
    }
}
