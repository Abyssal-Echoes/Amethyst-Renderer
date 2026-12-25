package dev.voidclient.amethyst.worldgen;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.junit.jupiter.api.Test;

class SurfaceRulesTest {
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
