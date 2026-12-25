package dev.voidclient.upscale.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.voidclient.upscale.WorldUpscaler;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The poses the first-person arms are drawn with (see HandMotion and the shared class of this name). */
@Mixin(ItemInHandRenderer.class)
public abstract class FirstPersonHandsMixin {
    @Inject(
        method = "submitHandsWithItems",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack;mulPose(Lorg/joml/Quaternionfc;)V", ordinal = 1,
            shift = At.Shift.AFTER)
    )
    private void mcupscaler$handPose(float partialTicks, PoseStack poseStack, SubmitNodeCollector collector, LocalPlayer player, int light,
        CallbackInfo ci) {
        WorldUpscaler.handsSubmitted(poseStack.last().pose(), RenderSystem.getModelViewStack());
    }

    // The bare arm; the arms holding a map have their own method.
    @Inject(method = "renderPlayerArm", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;getPlayerRenderer(Lnet/minecraft/client/player/AbstractClientPlayer;)Lnet/minecraft/client/renderer/entity/player/AvatarRenderer;"))
    private void mcupscaler$armPose(PoseStack poseStack, SubmitNodeCollector collector, int light, float inverseArmHeight, float attack,
        HumanoidArm arm, CallbackInfo ci) {
        WorldUpscaler.armSubmitted(arm == HumanoidArm.RIGHT, poseStack.last().pose(), RenderSystem.getModelViewStack());
    }

    @Inject(method = "renderMapHand", at = {
        @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/player/AvatarRenderer;renderRightHand(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ILnet/minecraft/resources/Identifier;Z)V"),
        @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/player/AvatarRenderer;renderLeftHand(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ILnet/minecraft/resources/Identifier;Z)V")
    })
    private void mcupscaler$mapHandPose(PoseStack poseStack, SubmitNodeCollector collector, int light, HumanoidArm arm, CallbackInfo ci) {
        WorldUpscaler.armSubmitted(arm == HumanoidArm.RIGHT, poseStack.last().pose(), RenderSystem.getModelViewStack());
    }

    // A held item.
    @Inject(method = "submitArmWithItem", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/ItemInHandRenderer;renderItem(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;I)V"))
    private void mcupscaler$itemPose(AbstractClientPlayer player, float partialTicks, float xRot, InteractionHand hand, float attack,
        ItemStack itemStack, float inverseArmHeight, PoseStack poseStack, SubmitNodeCollector collector, int light, CallbackInfo ci) {
        HumanoidArm arm = hand == InteractionHand.MAIN_HAND ? player.getMainArm() : player.getMainArm().getOpposite();
        WorldUpscaler.armSubmitted(arm == HumanoidArm.RIGHT, poseStack.last().pose(), RenderSystem.getModelViewStack());
    }
}
