package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HandTranslucencyTest {
    @Test
    void glassDoesNotPrimeOpaqueDepthBeforeWaterButItsFallbackStillDoes() {
        assertTrue(EntityDraws.deferVanillaDraw(EntityDraws.Kind.TRANSLUCENT, true, true));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.TRANSLUCENT, true, false));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.OPAQUE, true, true));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.GLINT_SHARED, true, true));
    }

    @Test
    void existingWorldAndBeaconPassesKeepTheirPolicy() {
        assertTrue(EntityDraws.deferVanillaDraw(EntityDraws.Kind.TRANSLUCENT, false, true));
        assertTrue(EntityDraws.deferVanillaDraw(EntityDraws.Kind.BEACON_TRANSLUCENT, false, true));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.BEACON_TRANSLUCENT, true, true));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.TRANSLUCENT, false, false));
        assertFalse(EntityDraws.deferVanillaDraw(EntityDraws.Kind.OPAQUE, false, true));
    }
}
