package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.voidclient.amethyst.worldgen.TerrainFill;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import org.apache.commons.lang3.mutable.MutableDouble;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Aquifer.NoiseBasedAquifer.class)
abstract class AquiferMixin implements TerrainFill.FluidResolver {
    @Shadow @Final private int skipSamplingAboveY;
    @Shadow @Final private Aquifer.FluidPicker globalFluidPicker;
    @Shadow private boolean shouldScheduleFluidUpdate;
    @Shadow public abstract BlockState computeSubstance(int x, int y, int z, double density);

    /** The barrier between waters, worked out for each block near one: one object serves the whole chunk. */
    @Unique private MutableDouble amethyst$barrier;

    @WrapOperation(method = "computeSubstance", at = @At(value = "NEW",
        target = "(D)Lorg/apache/commons/lang3/mutable/MutableDouble;"))
    private MutableDouble amethyst$reuseBarrier(double value, Operation<MutableDouble> original) {
        if (amethyst$barrier == null) amethyst$barrier = original.call(value);
        else amethyst$barrier.setValue(value);
        return amethyst$barrier;
    }

    // Keep the two unconditional cases small enough for the JIT to inline. Only the original aquifer
    // decides pressure, barriers, lava boundaries, local water levels and flowing updates.
    @Override public BlockState amethyst$resolve(int x, int y, int z, float density) {
        if (density > 0) {
            shouldScheduleFluidUpdate = false;
            return null;
        }
        if (y > skipSamplingAboveY) {
            shouldScheduleFluidUpdate = false;
            return globalFluidPicker.computeFluid(x, y, z).at(y);
        }
        return computeSubstance(x, y, z, density);
    }
}
