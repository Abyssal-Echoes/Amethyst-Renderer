package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.voidclient.amethyst.TerrainSampling;
import java.util.List;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(ShaderManager.class)
abstract class ShaderManagerMixin {
    @ModifyArg(method = "loadShader", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/preprocessor/GlslPreprocessor;process(Ljava/lang/String;)Ljava/util/List;"))
    private static String amethyst$optimizeTerrainSampling(String source, @Local(argsOnly = true) Identifier location) {
        return TerrainSampling.optimize(location, source);
    }

    /** This game stops when any of its pipelines fails; one of Amethyst's only logs a warning. */
    @WrapOperation(method = "apply(Lnet/minecraft/client/renderer/ShaderManager$Configs;Lnet/minecraft/server/packs/resources/ResourceManager;Lnet/minecraft/util/profiling/ProfilerFiller;)V",
        at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
    private boolean amethyst$optional(List<Object> failed, Object location, Operation<Boolean> original) {
        if (location instanceof Identifier id && id.getNamespace().equals("amethyst_renderer")) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Could not compile the pipeline {}", id);
            return false;
        }
        return original.call(failed, location);
    }
}
