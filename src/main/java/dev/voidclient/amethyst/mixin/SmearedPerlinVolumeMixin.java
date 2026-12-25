package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.voidclient.amethyst.worldgen.NoiseVolume;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(SmearedPerlinNoise.class)
abstract class SmearedPerlinVolumeMixin implements NoiseVolume.Smear {
    @Shadow protected abstract double computeFudgeY(double originalY, double relativeY);

    @Override public double amethyst$fudge(double raw, double fraction) {
        return computeFudgeY(raw, fraction);
    }

    @WrapMethod(method = "addToVolume")
    private void amethyst$addSmeared(DensityBuffer output, DensityVolume volume, double xzScale, double yScale,
                                     float amplitude, Operation<Void> original) {
        var source = (NoiseVolume.Source) this;
        NoiseVolume sampler = source.amethyst$lattice();
        if (sampler != null && NoiseVolume.enabled(volume, xzScale, yScale)) {
            sampler.add(source, this, output, volume, xzScale, yScale, amplitude);
        } else {
            original.call(output, volume, xzScale, yScale, amplitude);
        }
    }
}
