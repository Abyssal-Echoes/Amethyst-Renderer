package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BackgroundTerrainTest {
    private static final long MS = 1_000_000L;

    @Test
    void idleServerGetsManyRequestsAtOnce() {
        assertEquals(0L, BackgroundTerrain.interval(5 * MS));
        assertTrue(BackgroundTerrain.maxInFlight(5 * MS) >= 2);
    }

    @Test
    void busyServerGetsTwoSlowerRequests() {
        assertEquals(100 * MS, BackgroundTerrain.interval(20 * MS));
        assertEquals(2, BackgroundTerrain.maxInFlight(20 * MS));
        assertEquals(100 * MS, BackgroundTerrain.interval(30 * MS));
    }

    @Test
    void laggingServerGetsNone() {
        assertEquals(-1L, BackgroundTerrain.interval(31 * MS));
    }

    @Test
    void slowFramesHoldGenerationBack() {
        assertEquals(8, BackgroundTerrain.throttle(8, 400, 260));
        assertEquals(4, BackgroundTerrain.throttle(8, 70, 260));
        assertEquals(1, BackgroundTerrain.throttle(8, 30, 260));
    }

    @Test
    void framesHeldDownOnPurposeDoNotCount() {
        // VSync at 60, or the game's own 30 frames a second while idle.
        assertEquals(8, BackgroundTerrain.throttle(8, 60, 60));
        assertEquals(8, BackgroundTerrain.throttle(8, 30, 30));
    }
}
