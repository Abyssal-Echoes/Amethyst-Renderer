package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.systems.RenderPass;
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
    @WrapOperation(method = "render",
        at = @At(value = "INVOKE", ordinal = 0,
            target = "Lcom/mojang/blaze3d/buffers/Std140Builder;putVec3(FFF)Lcom/mojang/blaze3d/buffers/Std140Builder;"))
    private Std140Builder amethyst$addReach(Std140Builder builder, float x, float y, float z,
            Operation<Std140Builder> original) {
        return builder.putVec4(x, y, z, HorizonRenderer.cloudReach());
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void amethyst$hide(CallbackInfo callback) {
        if (ShaderPacks.hidesClouds()) {
            callback.cancel();
        }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderPass;drawIndexed(IIIII)V"))
    private void amethyst$record(RenderPass pass, int count, int instances, int first, int baseVertex, int firstInstance,
            Operation<Void> original) {
        if (utb == null || !EntityDraws.recordClouds(ubo.currentBuffer(), utb.currentBuffer(), quadCount)) {
            original.call(pass, count, instances, first, baseVertex, firstInstance);
        }
    }
}
