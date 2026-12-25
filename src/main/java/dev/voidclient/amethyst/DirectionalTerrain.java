package dev.voidclient.amethyst;

import net.minecraft.world.phys.Vec3;

/** Which sides of a section face away from the camera and need no drawing. {@link TerrainVertices} sorts the quads. */
public final class DirectionalTerrain {
    /** The benchmark flag wins over the settings screen, which applies after a restart. */
    public static final boolean ENABLED = System.getProperty("amethyst.disableDirectionalTerrain") != null
        ? !Boolean.getBoolean("amethyst.disableDirectionalTerrain") : GraphicsProfiles.hiddenFaceCulling();

    private DirectionalTerrain() {}

    public record View(int positiveX, int negativeX, int positiveY, int negativeY, int positiveZ, int negativeZ) {
        public static View of(Vec3 camera) {
            return new View(positive(camera.x), negative(camera.x),
                positive(camera.y), negative(camera.y), positive(camera.z), negative(camera.z));
        }

        private static int positive(double coordinate) {
            return (int) Math.floor((coordinate + 1.0) / 16.0);
        }

        private static int negative(double coordinate) {
            return (int) Math.ceil((coordinate - 17.0) / 16.0);
        }

        int culledFaces(int x, int y, int z) {
            int mask = 0;
            if (x > positiveX) mask |= 1;
            if (x < negativeX) mask |= 2;
            if (y > positiveY) mask |= 4;
            if (y < negativeY) mask |= 8;
            if (z > positiveZ) mask |= 16;
            if (z < negativeZ) mask |= 32;
            return mask;
        }
    }

    /** The vertex color alpha of a quad facing direction {@code face}; shader pack programs read the normal from it. */
    public static final int NORMAL_ALPHA = 248;
}
