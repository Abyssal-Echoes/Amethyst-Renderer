package dev.voidclient.amethyst.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.lang.reflect.Method;
import java.util.Random;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.junit.jupiter.api.Test;

class NoiseVolumeTest {
    // Unit tests run without Fabric mixins, so the reference implementation is Minecraft's own volume sampler.
    private static final class Reference extends PerlinNoise implements NoiseVolume.Source {
        final NoiseVolume volume;
        Reference(long seed) {
            super(RandomSource.create(seed));
            volume = new NoiseVolume(perms, offsetX, offsetY, offsetZ);
            for (int i = 0; i < 256; i++) {
                Gradient g = permuteToGrad(i);
                volume.gradient(i, g.x(), g.y(), g.z());
            }
        }
        @Override public NoiseVolume amethyst$lattice() { return volume; }
        @Override public double amethyst$wrap(double x) { return wrap(x); }
    }

    @Test
    void matchesEveryFloatInBothSamplers() throws Exception {
        Method fudge = SmearedPerlinNoise.class.getDeclaredMethod("computeFudgeY", double.class, double.class);
        fudge.setAccessible(true);
        var random = new Random(31249);
        for (int run = 0; run < 64; run++) {
            long seed = random.nextLong();
            var plain = new Reference(seed);
            var smeared = new SmearedPerlinNoise(RandomSource.create(seed), 0.1 + random.nextDouble() * 4);
            var grid = new DensityVolume(2 + run % 7, 2 + run * 7 % 83, 3 + run % 4,
                random.nextInt(-30000000, 30000000), -128, random.nextInt(-30000000, 30000000),
                1 << (run % 4), 1 << (run % 5), 1 << (run % 3));
            var expected = DensityBuffer.createUnpooled(grid.size());
            var actual = DensityBuffer.createUnpooled(grid.size());
            for (int i = 0; i < grid.size(); i++) {
                float initial = random.nextFloat() - 0.5f;
                expected.set(i, initial);
                actual.set(i, initial);
            }
            double sx = Math.scalb(random.nextDouble(), run % 18 - 9);
            double sy = run % 8 == 0 ? 0 : Math.scalb(random.nextDouble() - 0.5, run % 20 - 10);
            NoiseVolume.Smear adjust = (raw, fraction) -> {
                try {
                    return (double) fudge.invoke(smeared, raw, fraction);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            };
            for (boolean smear : new boolean[] {false, true}) {
                float amplitude = random.nextFloat() - 0.5f;
                (smear ? smeared : plain).addToVolume(expected, grid, sx, sy, amplitude);
                plain.volume.add(plain, smear ? adjust : null, actual, grid, sx, sy, amplitude);
                for (int i = 0; i < grid.size(); i++) {
                    assertEquals(Float.floatToRawIntBits(expected.get(i)), Float.floatToRawIntBits(actual.get(i)));
                }
            }
        }
    }

    @Test
    void oreRuleSkipsOnlyLayersWithNoPossibleCandidates() {
        var grid = new DensityVolume(3, 5, 2, -33, -64, 82);
        var buffer = DensityBuffer.createUnpooled(grid.size());
        buffer.fill(-1);
        buffer.set(grid.indexUnchecked(2, 0, 1), Float.MIN_VALUE);
        buffer.set(grid.indexUnchecked(1, 1, 0), 0);
        buffer.set(grid.indexUnchecked(1, 2, 1), Float.NaN);
        buffer.set(grid.indexUnchecked(2, 3, 0), -0.0f);
        buffer.set(grid.indexUnchecked(0, 4, 0), 1);
        assertArrayEquals(new boolean[] {true, false, true, false, true}, SurfaceRules.oreLayers(buffer, grid));
    }
}
