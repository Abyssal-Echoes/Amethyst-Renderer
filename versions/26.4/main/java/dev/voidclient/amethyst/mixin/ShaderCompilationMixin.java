package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.pipeline.PipelineBuilder;
import dev.voidclient.amethyst.TerrainBatches;
import dev.voidclient.amethyst.VulkanCompilers;
import java.util.concurrent.Executor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Keep native Vulkan compilation off the shared pool that also loads resources and generates chunks. */
@Mixin(value = PipelineBuilder.class, remap = false)
abstract class ShaderCompilationMixin {
    @ModifyVariable(method = "compilePipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Subpass;Lcom/mojang/blaze3d/pipeline/ShaderSource;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
        at = @At("HEAD"), argsOnly = true)
    private Executor amethyst$compileExecutor(Executor original) {
        return TerrainBatches.isVulkan() ? VulkanCompilers.executor() : original;
    }
}
