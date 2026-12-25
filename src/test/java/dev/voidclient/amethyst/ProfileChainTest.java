package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voidclient.amethyst.GraphicsProfiles.Setting;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProfileChainTest {
    private static final String WORLD = "save:New World";
    private static final String DIMENSION = WORLD + "|minecraft:overworld";

    private static int resolve(Map<String, Integer> values, String key) {
        return GraphicsProfiles.Chain.inherited(values, key);
    }

    @Test
    void nothingSetUsesZero() {
        assertEquals(0, resolve(Map.of(), DIMENSION));
        assertEquals(0, resolve(Map.of(), WORLD));
        assertEquals(0, resolve(Map.of(), GraphicsProfiles.DEFAULTS));
        assertEquals(0, resolve(Map.of(), null));
    }

    @Test
    void dimensionFollowsWorldThenDefaults() {
        var values = new HashMap<String, Integer>();
        values.put(GraphicsProfiles.DEFAULTS, 64);
        assertEquals(64, resolve(values, DIMENSION));
        values.put(WORLD, 128);
        assertEquals(128, resolve(values, DIMENSION));
        values.put(DIMENSION, 32);
        assertEquals(32, resolve(values, DIMENSION));
        assertEquals(128, resolve(values, WORLD));
        assertEquals(64, resolve(values, "server:play.example.net"));
    }

    @Test
    void zeroIsAChoiceAndStopsInheritance() {
        var values = Map.of(GraphicsProfiles.DEFAULTS, 12, WORLD, 0);
        assertEquals(0, resolve(values, DIMENSION));
    }

    @Test
    void anotherWorldsDimensionDoesNotLeak() {
        var values = Map.of("save:Other|minecraft:overworld", 8);
        assertEquals(0, resolve(values, DIMENSION));
    }

    @Test
    void settingsRejectOutOfRangeValues() {
        assertTrue(Setting.RENDER_LIMIT.valid(0));
        assertFalse(Setting.RENDER_LIMIT.valid(1));
        assertTrue(Setting.RENDER_LIMIT.valid(2));
        assertTrue(Setting.RENDER_LIMIT.valid(32));
        assertFalse(Setting.RENDER_LIMIT.valid(33));
        assertTrue(Setting.DISTANT_TERRAIN.valid(256));
        assertFalse(Setting.DISTANT_TERRAIN.valid(24));
        assertTrue(Setting.DISTANT_TERRAIN.valid(2048));
        assertTrue(Setting.DISTANT_TERRAIN.valid(GraphicsProfiles.WHOLE_WORLD));
        assertFalse(Setting.DISTANT_TERRAIN.valid(GraphicsProfiles.WHOLE_WORLD + 16));
        assertTrue(Setting.UPSCALING.valid(1));
        assertTrue(Setting.UPSCALING.valid(3));
        assertFalse(Setting.UPSCALING.valid(4));
        for (var entry : Map.of(
            Setting.UPSCALING, DlssProfiles.METHODS, Setting.UPSCALE_QUALITY, DlssProfiles.QUALITIES,
            Setting.FRAME_GENERATION, DlssProfiles.GENERATORS, Setting.REFLEX, DlssProfiles.LATENCY).entrySet()) {
            assertFalse(entry.getKey().valid(-1));
            for (int i = 0; i < entry.getValue().length; i++) assertTrue(entry.getKey().valid(i));
            assertFalse(entry.getKey().valid(entry.getValue().length));
        }
    }
}
