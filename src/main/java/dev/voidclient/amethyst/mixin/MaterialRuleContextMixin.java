package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.voidclient.amethyst.worldgen.SurfaceRules;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MaterialRuleContext.class)
abstract class MaterialRuleContextMixin implements SurfaceRules.DensityCapture {
    @Shadow @Final private DensityVolume expectedVolume;
    @Unique private DensityFunction amethyst$requested;
    @Unique private DensityBuffer amethyst$density;

    @Override public DensityVolume amethyst$volume() { return expectedVolume; }

    @Override public void amethyst$watch(DensityFunction function) {
        amethyst$requested = function;
        amethyst$density = null;
    }

    @Override public DensityBuffer amethyst$take() {
        var result = amethyst$density;
        amethyst$watch(null);
        return result;
    }

    // Borrow the exact prefilled buffer for the duration of this rule's compilation.
    @Inject(method = "getDensitiesInChunk", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
        target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensitySampler$Bound;sampleVolume(Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;)V"))
    private void amethyst$remember(DensityFunction function, boolean prefill, CallbackInfoReturnable<?> ci,
            @Local DensityBuffer buffer) {
        if (amethyst$requested == function) {
            amethyst$density = buffer;
            amethyst$requested = null;
        }
    }
}
