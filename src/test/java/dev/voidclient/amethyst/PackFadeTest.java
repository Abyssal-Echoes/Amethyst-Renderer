package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PackFadeTest {
    @Test
    void theOldPictureStaysUntilThePackHasBuiltItsLightUp() {
        // At 120 fps frames come fast: time holds the picture. At 40 fps the frames do.
        assertEquals(1.0F, PackFade.strength(0, 0.0));
        assertEquals(1.0F, PackFade.strength(12, 0.1));
        assertEquals(1.0F, PackFade.strength(14, 0.35));
        assertEquals(0.0F, PackFade.strength(48, 0.4));
        float last = 1.0F;
        for (int frame = 0; frame < 60; frame++) {
            float now = PackFade.strength(frame, frame / 120.0);
            assertTrue(now <= last);
            last = now;
        }
        assertEquals(0.0F, last);
        // Never a still picture for long, however slow the game.
        assertEquals(0.0F, PackFade.strength(3, 0.8));
    }
}
