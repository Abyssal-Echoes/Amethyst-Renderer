package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Random;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

class FarWorldTest {
    private static final double NEAR = 2048 * 16, WORLD = GraphicsProfiles.WHOLE_WORLD * 16.0;

    private static void choose(FarWorld.Key key, double x, double z, double near, double far, ArrayList<FarWorld.Key> out) {
        if (!FarWorld.needed(key, x, z, near, far)) return;
        if (!FarWorld.split(key, x, z)) {
            out.add(key);
            return;
        }
        for (int i = 0; i < 4; i++) choose(key.child(i), x, z, near, far, out);
    }

    private static ArrayList<FarWorld.Key> choose(double x, double z, double near, double far) {
        var keys = new ArrayList<FarWorld.Key>();
        for (int i = 0; i < 4; i++) choose(new FarWorld.Key(FarWorld.TOP, (i & 1) - 1, (i >> 1) - 1), x, z, near, far, keys);
        return keys;
    }

    @Test
    void everyPlaceOfTheWorldPastTheNearTerrainHasExactlyOneTile() {
        for (double[] at : new double[][] {{0, 0}, {4300, 6900}, {29_999_000, -29_999_000}}) {
            double inner = FarWorld.inner(NEAR, 200);
            var keys = choose(at[0], at[1], inner, WORLD);
            assertTrue(keys.size() < 1000, "tiles: " + keys.size());
            var random = new Random(7);
            for (int i = 0; i < 4000; i++) {
                double angle = random.nextDouble() * Math.PI * 2, away = inner * Math.pow(WORLD / inner, random.nextDouble());
                double x = at[0] + Math.cos(angle) * away, z = at[1] + Math.sin(angle) * away;
                if (Math.abs(x) >= Level.MAX_LEVEL_SIZE || Math.abs(z) >= Level.MAX_LEVEL_SIZE || away >= WORLD) continue;
                long holding = keys.stream().filter(key -> x >= (double) key.x() * key.size() && x < (key.x() + 1.0) * key.size()
                    && z >= (double) key.z() * key.size() && z < (key.z() + 1.0) * key.size()).count();
                assertEquals(1, holding, "at " + x + ", " + z);
            }
        }
    }

    @Test
    void aShorterReachNeedsFewerTiles() {
        double inner = FarWorld.inner(NEAR, 100);
        assertTrue(choose(0, 0, inner, 4096 * 16).size() < choose(0, 0, inner, WORLD).size() / 2);
        assertFalse(FarWorld.needed(new FarWorld.Key(0, 0, 0), 0, 0, inner, WORLD));
    }

    @Test
    void theNearTerrainFadesOutCloserBelowAHighCamera() {
        assertEquals(NEAR * 0.91, FarWorld.inner(NEAR, 0), 1.0);
        assertTrue(FarWorld.inner(NEAR, 20_000) < NEAR * 0.7);
        assertEquals(0.0, FarWorld.inner(NEAR, 40_000));
    }

    @Test
    void shaderPacksDrawTheLandPastTheBlocksWithTheirDistantPrograms() {
        for (var mode : java.util.List.of(PackTranslator.Mode.DH_TERRAIN, PackTranslator.Mode.DH_WATER,
                PackTranslator.Mode.LOD, PackTranslator.Mode.LOD_WATER)) {
            var near = PackTranslator.translate("void main(){ gl_Position = ftransform(); }",
                "void main(){ gl_FragColor = vec4(1.0); }", "", mode, java.util.List.of(), 330);
            var far = PackTranslator.far(near);
            assertTrue(far.vertex().contains("#define AMETHYST_FAR\n"));
            assertTrue(far.fragment().contains("#define AMETHYST_FAR\n"));
            assertFalse(near.vertex().contains("#define AMETHYST_FAR\n"));
            assertTrue(far.vertex().indexOf("#version") < far.vertex().indexOf("#define AMETHYST_FAR"));
        }
        assertEquals(null, PackTranslator.far(PackTranslator.translate("void main(){ gl_Position = ftransform(); }",
            "void main(){ gl_FragColor = vec4(1.0); }", "", PackTranslator.Mode.TERRAIN, java.util.List.of(), 330)));
    }
}
