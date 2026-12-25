package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import dev.voidclient.amethyst.Programs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Compiles Amethyst's pipelines its own way, also when the game drops all pipelines and needs one again. */
@Mixin(value = VulkanDevice.class, remap = false)
abstract class ShaderCompilationMixin {
    @Inject(method = "compilePipeline", at = @At("HEAD"), cancellable = true)
    private void amethyst$compile(RenderPipeline pipeline, ShaderSource source,
            CallbackInfoReturnable<VulkanRenderPipeline> callback) {
        if (Programs.handles(pipeline)) {
            callback.setReturnValue(Programs.compile((VulkanDevice) (Object) this, pipeline, source));
        }
    }
}
