package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.IntBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;

class CommandListTest {
    @Test
    void skipsExactlyTheHiddenFacesAndKeepsUnclassifiedQuads() {
        var random = new Random(9);
        var commands = new CommandList();
        var out = IntBuffer.allocate(7 * CommandList.INTS);
        assertEquals(0, CommandList.faceMask(null));
        for (int trial = 0; trial < 80; trial++) {
            int[] ranges = new int[8];
            for (int i = 1; i < 8; i++) ranges[i] = ranges[i - 1] + random.nextInt(4);
            for (int culled = 0; culled < 64; culled++) {
                commands.clear();
                int largest = commands.addVisibleRanges(ranges, culled & CommandList.faceMask(ranges), 120, 99);
                commands.writeTo(out.clear(), false);
                out.flip();
                int max = 0;
                int actual = 0;
                while (out.hasRemaining()) {
                    int count = out.get();
                    assertTrue(count > 0);
                    max = Math.max(max, count);
                    assertEquals(1, out.get());
                    assertEquals(0, out.get());
                    int start = (out.get() - 120) / 4;
                    actual |= ((1 << (count / 6)) - 1) << start;
                    assertEquals(99, out.get());
                }
                int expected = 0;
                for (int face = 0; face < 7; face++) {
                    if ((culled & (1 << face)) == 0) {
                        for (int q = ranges[face]; q < ranges[face + 1]; q++) expected |= 1 << q;
                    }
                }
                assertEquals(expected, actual);
                assertEquals(largest, max);
            }
        }
    }
}
