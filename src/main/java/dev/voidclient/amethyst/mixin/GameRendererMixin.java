package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.DeferredSections;
import dev.voidclient.amethyst.HorizonRenderer;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
    /** Lets the chosen shader pack load in menus and loading screens, before a world is drawn. */
    @Inject(method = "render", at = @At("HEAD"))
    private void amethyst$frame(CallbackInfo callback) {
        ShaderPacks.frame();
    }

    /** The camera state does not include view bobbing, hurt tilt or nausea, but this matrix does. */
    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private Matrix4f amethyst$captureProjection(Matrix4f projection) {
        HorizonRenderer.captureProjection(projection);
        return projection;
    }

    /** Shader packs draw the hand with their own program, so its draws are kept. */
    @Inject(method = "render3dHud", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"))
    private void amethyst$beforeHand(CallbackInfo callback) {
        ShaderPacks.beforeHand();
    }

    /** Once the hand is drawn and its render pass closed, the rest of the shader pack runs. */
    @Inject(method = "render3dHud", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/fog/FogRenderer;getBuffer(Lnet/minecraft/client/renderer/fog/FogRenderer$FogMode;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private void amethyst$afterHand(CallbackInfo callback) {
        ShaderPacks.afterHand(true);
    }

    /** If the hand was not drawn this frame, the shader pack finishes here. */
    @Inject(method = "renderLevel", at = @At("TAIL"))
    private void amethyst$finishPack(CallbackInfo callback) {
        ShaderPacks.afterHand(false);
        ShaderPacks.fade();
        DeferredSections.run();
    }
}
