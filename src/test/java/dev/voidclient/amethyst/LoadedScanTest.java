package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class LoadedScanTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 5, 19})
    void visitsEverySquareChunkOnceNearestFirst(int radius) {
        var scan = new HorizonRenderer.LoadedScan();
        scan.start(-7, 100, radius);
        var seen = new HashSet<Long>();
        int[] position = new int[2];
        int lastRing = 0;
        while (scan.next(position) != null) {
            int ring = Math.max(Math.abs(position[0] + 7), Math.abs(position[1] - 100));
            assertTrue(ring <= radius, "outside the square");
            assertTrue(ring >= lastRing, "a nearer ring came later");
            lastRing = ring;
            assertTrue(seen.add(((long) position[0] << 32) ^ (position[1] & 0xffffffffL)), "visited twice");
        }
        assertEquals((2 * radius + 1) * (2 * radius + 1), seen.size());
        assertNull(scan.next(position));
    }

    @Test
    void doesNothingBeforeStart() {
        var scan = new HorizonRenderer.LoadedScan();
        assertFalse(scan.started());
        assertNull(scan.next(new int[2]));
    }
}
