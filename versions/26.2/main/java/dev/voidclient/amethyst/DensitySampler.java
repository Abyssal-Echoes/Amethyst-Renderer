package dev.voidclient.amethyst;

import net.minecraft.world.level.levelgen.DensityFunction;

/** A density function with the world's seed; this version's functions are asked directly. */
record DensitySampler(DensityFunction function) {
    float sampleValue(SamplerContext context, int x, int y, int z) {
        return (float) function.compute(new DensityFunction.SinglePointContext(x, y, z));
    }
}
