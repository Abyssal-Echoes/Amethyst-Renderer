package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.function.DoubleBinaryOperator;
import org.junit.jupiter.api.Test;

class SkylineTest {
    private static final int SIDE = Skyline.SIDE;

    private static Skyline.Entry unit(int level, int x, int z, DoubleBinaryOperator height) {
        var ground = new float[SIDE * SIDE];
        var top = new float[SIDE * SIDE];
        var key = new VoxelLod.Key(level, x, z);
        double cell = key.size() / (double) SIDE;
        float highest = Skyline.NONE;
        for (int v = 0; v < SIDE; v++) {
            for (int u = 0; u < SIDE; u++) {
                float h = (float) height.applyAsDouble((x * SIDE + u + 0.5) * cell, (z * SIDE + v + 0.5) * cell);
                ground[v * SIDE + u] = h;
                top[v * SIDE + u] = h + 3;
                highest = Math.max(highest, h + 3);
            }
        }
        return new Skyline.Entry(key, new Skyline.Relief(ground, top), highest, true);
    }

    /** Whether the straight line between two points runs through ground, in cells of level 0. */
    private static boolean blocked(HashMap<VoxelLod.Key, Skyline.Entry> units, double[] from, double[] to) {
        double dx = to[0] - from[0], dy = to[1] - from[1], dz = to[2] - from[2];
        int steps = (int) (Math.sqrt(dx * dx + dz * dz) * 2);
        for (int i = 0; i < steps; i++) {
            double t = (double) i / steps;
            double x = from[0] + dx * t, y = from[1] + dy * t, z = from[2] + dz * t;
            for (int level = 0; level < VoxelData.LEVELS; level++) {
                int size = VoxelData.UNIT << level;
                var key = new VoxelLod.Key(level, (int) Math.floor(x / size), (int) Math.floor(z / size));
                var unit = units.get(key);
                if (unit == null) continue;
                double cell = size / (double) SIDE;
                int u = (int) ((x - key.x() * (double) size) / cell), v = (int) ((z - key.z() * (double) size) / cell);
                if (y < unit.relief().ground()[v * SIDE + u]) return true;
            }
        }
        return false;
    }

    @Test
    void hidesOnlyWhatNoLineReaches() {
        var random = new Random(11);
        int hiddenUnits = 0, hiddenSquares = 0;
        for (int world = 0; world < 12; world++) {
            double steep = 20 + random.nextInt(90), a = random.nextDouble() * 6, b = random.nextDouble() * 6;
            DoubleBinaryOperator hills = (x, z) -> 80 + steep * Math.sin(x / 190 + a) * Math.cos(z / 230 + b)
                + 12 * Math.sin(x / 31 + z / 47);
            // Fine units around the origin and coarser ones past them, as a camera there has.
            var units = new HashMap<VoxelLod.Key, Skyline.Entry>();
            for (int z = -8; z < 8; z++) {
                for (int x = -8; x < 8; x++) {
                    boolean near = x >= -4 && x < 4 && z >= -4 && z < 4;
                    int level = near ? 0 : 1;
                    var key = new VoxelLod.Key(level, near ? x : x >> 1, near ? z : z >> 1);
                    units.computeIfAbsent(key, k -> unit(k.level(), k.x(), k.z(), hills));
                }
            }
            double slack = world % 3 * 0.7;
            double cx = random.nextInt(300) - 150 + 0.3, cz = random.nextInt(300) - 150 + 0.6;
            double cy = hills.applyAsDouble(cx, cz) + 14 + random.nextInt(30);
            var skyline = new Skyline();
            skyline.begin(cx, cy, cz, slack);
            var hidden = skyline.hidden(new ArrayList<>(units.values()));
            for (var key : hidden.keySet()) {
                long squares = hidden.get(key);
                if (squares == MeshCells.ALL) hiddenUnits++;
                else hiddenSquares += Long.bitCount(squares);
                var unit = units.get(key);
                double cell = key.size() / (double) SIDE;
                for (int i = 0; i < 500; i++) {
                    int c = random.nextInt(SIDE * SIDE);
                    int part = SIDE / MeshCells.SIDE;
                    if ((squares & 1L << c / SIDE / part * MeshCells.SIDE + c % SIDE / part) == 0) continue;
                    var to = new double[] {key.x() * (double) key.size() + (c % SIDE + random.nextDouble()) * cell,
                        unit.relief().top()[c] - 0.01, key.z() * (double) key.size() + (c / SIDE + random.nextDouble()) * cell};
                    double turn = random.nextDouble() * Math.PI * 2, lift = random.nextDouble() * 2 - 1;
                    var from = new double[] {cx + Math.cos(turn) * slack * Math.sqrt(1 - lift * lift), cy + lift * slack,
                        cz + Math.sin(turn) * slack * Math.sqrt(1 - lift * lift)};
                    assertTrue(blocked(units, from, to), "world " + world + " unit " + key + " can be seen");
                }
            }
        }
        assertTrue(hiddenUnits > 100, "units hidden: " + hiddenUnits);
        assertTrue(hiddenSquares > 300, "squares hidden: " + hiddenSquares);
    }

    @Test
    void groundThatIsNotWholeHidesNothing() {
        var wall = unit(0, 2, 0, (x, z) -> 300);
        var land = unit(0, 6, 0, (x, z) -> 60);
        var skyline = new Skyline();
        skyline.begin(64, 80, 64, 0.5);
        var hidden = skyline.hidden(List.of(land, wall));
        assertEquals((Long) MeshCells.ALL, hidden.get(land.key()));
        // The front of the wall hides its own back, and only that.
        assertEquals(0, hidden.get(wall.key()) & 0x010101010000L);
        var fading = new Skyline.Entry(wall.key(), wall.relief(), wall.highest(), false);
        skyline.begin(64, 80, 64, 0.5);
        assertTrue(skyline.hidden(List.of(land, fading)).isEmpty());
        skyline.begin(64, 80, 64, 0.5);
        assertTrue(skyline.hidden(List.of(land, new Skyline.Entry(wall.key(), null, 303, true))).isEmpty());
    }

    @Test
    void readsTheGroundFromAMesh() {
        // One upward face over the whole unit, a tree top over its first cell.
        int up = 1 << 23;
        int[] quads = {63 << 7 | up, 127 | 127 << 7 | 15 << 16, 0, 0, 80 << 7 | up, 3 | 3 << 7 | 15 << 16, 0, 0};
        var mesh = new LodMesher.Mesh(quads, new int[] {0, 0, 2, 2, 2, 2, 2, 2}, 0, 81);
        var none = new BitSet();
        var shape = Skyline.relief(mesh, null, none, true, 0, -64);
        assertEquals(0, shape.ground()[0]);
        assertEquals(17, shape.top()[0]);
        assertEquals(0, shape.top()[1]);
        // Chunks the game draws hide nothing here: 16 blocks are two cells.
        none.set(1);
        shape = Skyline.relief(mesh, null, none, true, 0, -64);
        assertEquals(0, shape.ground()[1]);
        assertEquals(Skyline.NONE, shape.ground()[2]);
        assertEquals(Skyline.NONE, shape.ground()[SIDE + 3]);
        assertEquals(0, shape.ground()[4]);
        // The ground of chunks is known from the blocks, and only there.
        var heights = new float[SIDE * SIDE];
        Arrays.fill(heights, -20);
        var missing = new boolean[SIDE * SIDE];
        missing[7] = true;
        var known = Skyline.relief(mesh, new LodMesher.Ground(heights, missing), new BitSet(), false, 0, -64);
        assertEquals(-20, known.ground()[0]);
        assertEquals(Skyline.NONE, known.ground()[7]);
        assertFalse(known.top()[0] < 17);
    }
}
