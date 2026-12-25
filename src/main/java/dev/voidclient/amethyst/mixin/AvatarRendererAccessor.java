package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(AvatarRenderer.class)
public interface AvatarRendererAccessor {
    @Invoker("setupRotations")
    void amethyst$rotate(AvatarRenderState state, PoseStack stack, float bodyRotation, float scale);

    @Invoker("scale")
    void amethyst$scale(AvatarRenderState state, PoseStack stack);
}
