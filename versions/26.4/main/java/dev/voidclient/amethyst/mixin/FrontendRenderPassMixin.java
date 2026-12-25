package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The game refuses to read a texture in a pass that draws into it, whichever parts are meant. Shader packs need it:
 * each mip level is made from the one before, and shadow programs may name the buffers they write. The game keeps
 * these images in Vulkan's general layout, which allows both.
 */
@Mixin(value = FrontendRenderPass.class, remap = false)
abstract class FrontendRenderPassMixin {
    @WrapOperation(method = "setUniform(Ljava/lang/String;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)V",
        at = @At(value = "INVOKE", target = "Ljava/util/List;contains(Ljava/lang/Object;)Z"))
    private boolean amethyst$readOwnTextures(List<?> attachments, Object texture, Operation<Boolean> original) {
        return original.call(attachments, texture) && !((GpuTexture) texture).getLabel().startsWith("Amethyst");
    }
}
