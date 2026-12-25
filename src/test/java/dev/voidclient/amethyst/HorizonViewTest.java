package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.client.renderer.fog.FogData;
import org.junit.jupiter.api.Test;

class HorizonViewTest {
    private static FogData fog(float start, float end) {
        var fog = new FogData();
        fog.environmentalStart = start;
        fog.environmentalEnd = end;
        return fog;
    }

    private static float at(FogData fog, float distance) {
        return (distance - fog.environmentalStart) / (fog.environmentalEnd - fog.environmentalStart);
    }

    @Test
    void clearWeatherIsThinnedAndThickFogIsNot() {
        assertEquals(1.0F, HorizonView.clearness(fog(0, 1024)));
        assertEquals(0.5F, HorizonView.clearness(fog(-160, 768)), 1.0e-6F);
        assertEquals(0.0F, HorizonView.clearness(fog(10, 96)));
    }

    @Test
    void blendingMixesTheStrengthAtEveryDistance() {
        for (float amount : new float[] {0.0F, 0.25F, 1.0F}) {
            var fog = fog(-160, 768);
            HorizonView.blendFog(fog, 0, 16384, amount);
            for (float distance : new float[] {0, 200, 700}) {
                float expected = at(fog(-160, 768), distance) * (1 - amount) + distance / 16384 * amount;
                assertEquals(expected, at(fog, distance), 1.0e-5F);
            }
        }
    }

    @Test
    void distantFogStaysTheSameOnceApplied() {
        var fog = fog(0, 1024);
        float[] range = HorizonView.fog(fog, 192, 32768);
        assertEquals(at(fog, 192), (192 - range[0]) / (range[1] - range[0]), 1.0e-5F);
        assertArrayEquals(range, HorizonView.fog(fog(range[0], range[1]), 192, 32768), 8.0F);
        assertTrue(range[1] > 32768);
    }
}
