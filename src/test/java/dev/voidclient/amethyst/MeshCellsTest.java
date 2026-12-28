package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import org.junit.jupiter.api.Test;

class MeshCellsTest {
    private static final int SIDE = VoxelData.UNIT / MeshCells.SIDE;

    /** Faces of random places and sizes; the last number of each is its own. */
    private static LodMesher.Mesh mesh(Random random, int perDirection, int largest) {
        var starts = new int[8];
        var quads = new int[perDirection * 7 * 4];
        for (int d = 0; d < 7; d++) {
            starts[d] = d * perDirection;
            for (int i = d * perDirection; i < (d + 1) * perDirection; i++) {
                int x = random.nextInt(128), y = random.nextInt(300), z = random.nextInt(128);
                int face = d < 6 ? d : 1;
                int first = random.nextInt(Math.min(largest, 128 - (face < 4 ? x : z)));
                int second = random.nextInt(face < 2 ? Math.min(largest, 128 - z) : largest);
                quads[i * 4] = x | y << 7 | z << 16 | face << 23;
                quads[i * 4 + 1] = first | second << 7;
                quads[i * 4 + 3] = i;
            }
        }
        starts[7] = 7 * perDirection;
        return new LodMesher.Mesh(quads, starts, 0, 400);
    }

    @Test
    void keepsEveryFaceInItsDirection() {
        var mesh = mesh(new Random(3), 500, 40);
        var cells = new MeshCells(mesh, 0);
        for (int d = 0; d < 6; d++) {
            var before = new HashSet<Integer>();
            var after = new HashSet<Integer>();
            for (int i = mesh.starts()[d]; i < mesh.starts()[d + 1]; i++) {
                before.add(mesh.quads()[i * 4 + 3]);
                after.add(cells.quads[i * 4 + 3]);
                int face = cells.quads[i * 4 + 3] * 4;
                assertArrayEquals(Arrays.copyOfRange(mesh.quads(), face, face + 4),
                    Arrays.copyOfRange(cells.quads, i * 4, i * 4 + 4));
            }
            assertEquals(before, after);
        }
        int clear = mesh.starts()[6] * 4;
        assertArrayEquals(Arrays.copyOfRange(mesh.quads(), clear, mesh.quads().length),
            Arrays.copyOfRange(cells.quads, clear, cells.quads.length));
    }

    @Test
    void drawsEveryFaceThatMayBeSeen() {
        var random = new Random(5);
        var out = new int[MeshCells.ROOM];
        int left = 0;
        for (int round = 0; round < 60; round++) {
            int level = round % 5, scale = 1 << level;
            var mesh = mesh(random, 1500, round % 2 == 0 ? 3 : 60);
            var cells = new MeshCells(mesh, level);
            double x = (random.nextDouble() * 3 - 2) * 128 * scale, z = (random.nextDouble() * 3 - 2) * 128 * scale;
            double y = random.nextDouble() * 400 * scale;
            long shown = random.nextLong();
            int length = cells.ranges(x, y, z, 128 * scale, 63, shown, out);
            var drawn = new boolean[mesh.starts()[6]];
            for (int i = 0; i < length; i += 2) {
                for (int q = out[i]; q < out[i] + out[i + 1]; q++) {
                    assertTrue(!drawn[q], "drawn twice");
                    drawn[q] = true;
                }
            }
            for (int q = 0; q < drawn.length; q++) {
                if (drawn[q]) continue;
                left++;
                int a = cells.quads[q * 4], b = cells.quads[q * 4 + 1];
                int fx = a & 127, fy = a >> 7 & 511, fz = a >> 16 & 127, d = a >> 23 & 7;
                int endX = d < 4 ? fx + (b & 127) : fx;
                int endZ = d < 2 ? fz + (b >> 7 & 511) : d < 4 ? fz : fz + (b & 127);
                int square = fz / SIDE * MeshCells.SIDE + fx / SIDE;
                // Tops above the eye and bottoms below it go wherever they lie.
                if (d == 0 && y >= fy * scale || d == 1 && y <= (fy + 1) * scale) continue;
                assertEquals(square, endZ / SIDE * MeshCells.SIDE + endX / SIDE, "in several squares");
                boolean away = switch (d) {
                    case 2 -> z + fz * scale <= 0;
                    case 3 -> z + (fz + 1) * scale >= 0;
                    case 4 -> x + fx * scale <= 0;
                    case 5 -> x + (fx + 1) * scale >= 0;
                    default -> false;
                };
                assertTrue(away || (shown & 1L << square) == 0, "face " + d + " left out");
            }
        }
        assertTrue(left > 10000, "faces left out: " + left);
    }

    @Test
    void knowsTheHeightsOfItsSquares() {
        int up = 1 << 23;
        int[] quads = {5 | 10 << 7 | 40 << 16 | up, 0, 0, 0, 1 | 1 << 16 | 20 << 7 | 2 << 23, 2 | 6 << 7, 0, 0};
        var cells = new MeshCells(new LodMesher.Mesh(quads, new int[] {0, 0, 1, 2, 2, 2, 2, 2}, 0, 60), 1);
        assertEquals(20, cells.low[16]);
        assertEquals(22, cells.high[16]);
        assertEquals(40, cells.low[0]);
        assertEquals(54, cells.high[0]);
        assertTrue(cells.high[1] < cells.low[1]);
    }
}
