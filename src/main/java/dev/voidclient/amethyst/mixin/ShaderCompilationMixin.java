package dev.voidclient.amethyst.mixin;

import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.voidclient.amethyst.VulkanCompilers;
import java.util.concurrent.Executor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Keep native Vulkan compilation off the shared pool that also loads resources and generates chunks. */
@Mixin(value = FrontendGpuDevice.class, remap = false)
abstract class ShaderCompilationMixin {
    @Shadow @Final private GpuDeviceBackend backend;

    @ModifyVariable(method = "compilePipeline", at = @At("HEAD"), argsOnly = true)
    private Executor amethyst$compileExecutor(Executor original) {
        return backend instanceof VulkanDevice ? VulkanCompilers.executor() : original;
    }
}
