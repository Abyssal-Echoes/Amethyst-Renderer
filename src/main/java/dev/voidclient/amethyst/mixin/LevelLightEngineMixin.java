package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.voidclient.amethyst.worldgen.ParallelLighting;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelLightEngine.class)
abstract class LevelLightEngineMixin {
    @Shadow @Final private LightEngine<?, ?> skyEngine;

    @WrapOperation(method = "runLightUpdates", at = @At(value = "INVOKE", ordinal = 0,
        target = "Lnet/minecraft/world/level/lighting/LightEngine;runLightUpdates()I"))
    private int amethyst$serverPropagation(LightEngine<?, ?> block, Operation<Integer> original) {
        int count = (Object) this instanceof ThreadedLevelLightEngine ? ParallelLighting.propagate(block, skyEngine) : 0;
        return count + original.call(block);
    }
}
