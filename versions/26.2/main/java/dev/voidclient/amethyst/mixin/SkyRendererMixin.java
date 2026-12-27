package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import dev.voidclient.amethyst.EntityDraws;
import dev.voidclient.amethyst.GameTextures;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.level.MoonPhase;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hides the sun, moon or stars when the shader pack turns them off in its shaders.properties, and hands the sun
 * and moon to the pack's {@code gbuffers_skytextured} program.
 */
@Mixin(SkyRenderer.class)
abstract class SkyRendererMixin {
    @Shadow @Final private TextureAtlas celestialsAtlas;
    @Shadow @Final private RenderSystem.AutoStorageIndexBuffer quadIndices;
    /** What the pass of the sun, moon or end flash was given: each opens its own. */
    @Unique private GpuBufferSlice amethyst$transforms;
    @Unique private GpuBuffer amethyst$vertices;
    @Unique private GpuBuffer amethyst$indices;

    /** Tilts the sun's path by the pack's sunPathRotation, after the game's turn about Y, as OptiFine and Iris do. */
    @Inject(method = "renderSunMoonAndStars", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/vertex/PoseStack;mulPose(Lorg/joml/Quaternionfc;)V", ordinal = 0,
        shift = At.Shift.AFTER))
    private void amethyst$sunPath(PoseStack pose, float sunAngle, float moonAngle, float starAngle,
            MoonPhase phase, float alpha, float starAlpha, CallbackInfo callback) {
        float rotation = ShaderPacks.sunPathRotation();
        if (rotation != 0.0F) {
            pose.mulPose(Axis.ZP.rotationDegrees(rotation));
        }
    }

    @Inject(method = "renderSun", at = @At("HEAD"), cancellable = true)
    private void amethyst$sun(float alpha, PoseStack pose, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("sun")) {
            callback.cancel();
        }
        EntityDraws.celestialStage(4);
    }

    @Inject(method = "renderMoon", at = @At("HEAD"), cancellable = true)
    private void amethyst$moon(MoonPhase phase, float alpha, PoseStack pose, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("moon")) {
            callback.cancel();
        }
        EntityDraws.celestialStage(5);
    }

    @Inject(method = "renderEndFlash", at = @At("HEAD"))
    private void amethyst$endFlash(PoseStack pose, float a, float b, float c, CallbackInfo callback) {
        EntityDraws.celestialStage(3);
    }

    @Inject(method = "renderStars", at = @At("HEAD"), cancellable = true)
    private void amethyst$stars(float alpha, PoseStack pose, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("stars")) {
            callback.cancel();
        }
    }

    @WrapOperation(method = {"renderSun", "renderMoon", "renderEndFlash"}, at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderPass;setUniform(Ljava/lang/String;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
    private void amethyst$bodyTransforms(RenderPass pass, String name, GpuBufferSlice slice, Operation<Void> original) {
        original.call(pass, name, slice);
        amethyst$transforms = slice;
    }

    @WrapOperation(method = {"renderSun", "renderMoon", "renderEndFlash"}, at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderPass;setVertexBuffer(ILcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
    private void amethyst$bodyVertices(RenderPass pass, int slot, GpuBufferSlice slice, Operation<Void> original) {
        original.call(pass, slot, slice);
        amethyst$vertices = slice.buffer();
    }

    @WrapOperation(method = {"renderSun", "renderMoon", "renderEndFlash"}, at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderPass;setIndexBuffer(Lcom/mojang/blaze3d/buffers/GpuBuffer;Lcom/mojang/blaze3d/IndexType;)V"))
    private void amethyst$bodyIndices(RenderPass pass, GpuBuffer buffer, IndexType type, Operation<Void> original) {
        original.call(pass, buffer, type);
        amethyst$indices = buffer;
    }

    @WrapOperation(method = {"renderSun", "renderMoon", "renderEndFlash"}, at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderPass;drawIndexed(IIIII)V"))
    private void amethyst$recordCelestial(RenderPass pass, int count, int instances, int first, int baseVertex,
            int firstInstance, Operation<Void> original) {
        if (!EntityDraws.recordCelestial(amethyst$transforms, amethyst$vertices, amethyst$indices, quadIndices.type(),
                baseVertex, GameTextures.view(celestialsAtlas), GameTextures.sampler(celestialsAtlas))) {
            original.call(pass, count, instances, first, baseVertex, firstInstance);
        }
    }
}
