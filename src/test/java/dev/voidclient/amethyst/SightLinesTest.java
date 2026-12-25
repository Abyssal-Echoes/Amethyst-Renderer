package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SightLinesTest {
    private static final int UNIT = VoxelData.UNIT;
    private final int layers = 40;
    private final long[] hiding = new long[layers * UNIT * 2];
    private final long[] beside = new long[hiding.length];

    private static boolean get(long[] bits, int x, int y, int z) {
        return (bits[(y * UNIT + z) * 2 + (x >> 6)] >>> (x & 63) & 1) != 0;
    }

    private void carve(int x, int y, int z) {
        hiding[(y * UNIT + z) * 2 + (x >> 6)] &= ~(1L << (x & 63));
    }

    @Test
    void reachesWhateverALineFromOutsideReaches() {
        var random = new Random(5);
        Arrays.fill(hiding, -1L);
        // Shafts, tunnels and rooms, some of them open to the sky.
        for (int cave = 0; cave < 160; cave++) {
            int x = random.nextInt(UNIT), y = random.nextInt(layers), z = random.nextInt(UNIT);
            int wide = 1 + random.nextInt(14), tall = 1 + random.nextInt(14), deep = 1 + random.nextInt(14);
            for (int i = x; i < Math.min(UNIT, x + wide); i++) {
                for (int j = y; j < Math.min(layers, y + tall); j++) {
                    for (int k = z; k < Math.min(UNIT, z + deep); k++) carve(i, j, k);
                }
            }
        }
        for (int y = 0; y < layers; y++) {
            for (int i = 0; i < UNIT; i++) {
                for (int side = 0; side < 4; side++) {
                    int x = side == 0 ? 0 : side == 1 ? UNIT - 1 : i;
                    int z = side == 2 ? 0 : side == 3 ? UNIT - 1 : i;
                    beside[(y * UNIT + z) * 2 + (x >> 6)] |= 1L << (x & 63);
                }
            }
        }
        var lines = new SightLines();
        lines.trace(hiding, beside, layers);
        int hits = 0;
        for (int i = 0; i < 400_000; i++) {
            int cx = random.nextInt(UNIT), cy = random.nextInt(layers), cz = random.nextInt(UNIT);
            if (get(hiding, cx, cy, cz)) continue;
            double x = cx + random.nextDouble(), y = cy + random.nextDouble(), z = cz + random.nextDouble();
            double dx = random.nextGaussian(), dy = random.nextGaussian(), dz = random.nextGaussian();
            double size = Math.sqrt(dx * dx + dy * dy + dz * dz) * 50;
            boolean out = false;
            while (true) {
                x += dx / size;
                y += dy / size;
                z += dz / size;
                if (x < 0 || z < 0 || x >= UNIT || z >= UNIT || y >= layers) {
                    out = true;
                    break;
                }
                if (y < 0 || get(hiding, (int) x, (int) y, (int) z)) break;
            }
            if (!out) continue;
            hits++;
            for (int direction : new int[] {dy > 0 ? 1 : 0, dz > 0 ? 3 : 2, dx > 0 ? 5 : 4}) {
                assertTrue(get(lines.from(direction), cx, cy, cz), "voxel " + cx + " " + cy + " " + cz + " toward " + direction);
            }
        }
        assertTrue(hits > 1000, "lines that got out: " + hits);
    }

    @Test
    void leavesOutCavesBehindABend() {
        Arrays.fill(hiding, -1L);
        for (int y = 5; y < layers; y++) carve(40, y, 40);
        for (int x = 40; x < 90; x++) carve(x, 5, 40);
        for (int z = 40; z < 90; z++) carve(89, 5, z);
        var lines = new SightLines();
        lines.trace(hiding, beside, layers);
        assertTrue(get(lines.from(1), 40, 5, 40));
        for (int direction = 0; direction < 6; direction++) {
            assertFalse(get(lines.from(direction), 60, 5, 40));
            assertFalse(get(lines.from(direction), 89, 5, 80));
        }
    }
}
