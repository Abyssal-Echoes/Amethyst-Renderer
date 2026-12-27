package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voidclient.amethyst.EntityDraws;
import dev.voidclient.amethyst.GameTextures;
import dev.voidclient.amethyst.ShaderPacks;
import java.util.function.Supplier;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.level.MoonPhase;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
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

    /** Tilts the sun's path by the pack's sunPathRotation, after the game's turn about Y, as OptiFine and Iris do. */
    @Inject(method = "renderSunMoonAndStars", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/vertex/PoseStack;rotateDegrees(Lcom/mojang/math/Axis;F)V", ordinal = 0,
        shift = At.Shift.AFTER))
    private void amethyst$sunPath(RenderPass pass, PoseStack pose, float sunAngle, float moonAngle, float starAngle,
            MoonPhase phase, float alpha, float starAlpha, CallbackInfo callback) {
        float rotation = ShaderPacks.sunPathRotation();
        if (rotation != 0.0F) {
            pose.rotateDegrees(Axis.ZP, rotation);
        }
    }

    @Inject(method = "renderSun", at = @At("HEAD"), cancellable = true)
    private void amethyst$sun(RenderPass pass, float alpha, PoseStack pose, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("sun")) {
            callback.cancel();
        }
        EntityDraws.celestialStage(4);
    }

    @Inject(method = "renderMoon", at = @At("HEAD"), cancellable = true)
    private void amethyst$moon(RenderPass pass, MoonPhase phase, float alpha, PoseStack pose, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("moon")) {
            callback.cancel();
        }
        EntityDraws.celestialStage(5);
    }

    @Inject(method = "renderEndFlash", at = @At("HEAD"))
    private void amethyst$endFlash(RenderPass pass, PoseStack pose, float a, float b, float c, CallbackInfo callback) {
        EntityDraws.celestialStage(3);
    }

    @Inject(method = "renderStars", at = @At("HEAD"), cancellable = true)
    private void amethyst$stars(RenderPass pass, float alpha, PoseStack pose, CallbackInfo callback) {
        if (ShaderPacks.switchedOff("stars")) {
            callback.cancel();
        }
    }

    @Inject(method = "drawCelestialBody", at = @At("HEAD"), cancellable = true)
    private void amethyst$recordCelestial(Supplier<String> label, RenderPass pass, GpuBufferSlice transforms,
            GpuBuffer indices, GpuBuffer vertices, int baseVertex, CallbackInfo callback) {
        // The game passes the shared quad indices first, then the body's own vertices.
        if (EntityDraws.recordCelestial(transforms, vertices, indices, quadIndices.type(), baseVertex,
                GameTextures.view(celestialsAtlas), GameTextures.sampler(celestialsAtlas))) {
            callback.cancel();
        }
    }
}
