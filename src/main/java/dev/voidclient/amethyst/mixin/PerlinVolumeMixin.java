package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.voidclient.amethyst.worldgen.NoiseVolume;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PerlinNoise.class)
abstract class PerlinVolumeMixin extends GradientNoise implements NoiseVolume.Source {
    @Unique private NoiseVolume amethyst$volume;

    protected PerlinVolumeMixin(RandomSource random) {
        super(random);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void amethyst$prepare(CallbackInfo ci) {
        Class<?> type = getClass();
        if (type != PerlinNoise.class && type != SmearedPerlinNoise.class) return;
        NoiseVolume volume = new NoiseVolume(perms, offsetX, offsetY, offsetZ);
        for (int i = 0; i < 256; i++) {
            Gradient g = permuteToGrad(i);
            volume.gradient(i, g.x(), g.y(), g.z());
        }
        amethyst$volume = volume;
    }

    @Override public NoiseVolume amethyst$lattice() { return amethyst$volume; }
    @Override public double amethyst$wrap(double x) { return wrap(x); }

    @WrapMethod(method = "addToVolume")
    private void amethyst$add(DensityBuffer output, DensityVolume volume, double xzScale, double yScale,
                              float amplitude, Operation<Void> original) {
        if (amethyst$volume != null && NoiseVolume.enabled(volume, xzScale, yScale)) {
            amethyst$volume.add(this, null, output, volume, xzScale, yScale, amplitude);
        } else {
            original.call(output, volume, xzScale, yScale, amplitude);
        }
    }
}
