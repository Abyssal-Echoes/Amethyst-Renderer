package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class DistantMaterialTest {
    @Test void syntheticCoastCarriesDhMaterialRatherThanJustTint() {
        int[] dhIds = {13, 5, 2, 9, 8, 12, 5, 9, 13, 13, 5};
        assertEquals(TerrainBiomes.GROUND_TYPES, dhIds.length);
        for (int i = 0; i < dhIds.length; ++i) {
            int fields = 0x03ffffff;
            int word = fields | DistantMaterial.bits(DistantMaterial.surface(i));
            assertEquals(fields, word & 0x03ffffff);
            assertEquals(dhIds[i], (word >>> 26) & 15);
        }
        assertEquals(0, DistantMaterial.surface(-1));
    }
}
