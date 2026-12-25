package dev.voidclient.amethyst;

import java.nio.ByteBuffer;

/** Direction marks for terrain quads that face no axis, which shader packs read as normals. */
final class SlantedQuads {
    /**
     * Quads that face no axis, such as the crossed planes of plants and vines, carry their direction in vertex
     * alpha: 232 + one of eight compass directions for upright ones, 240 + the direction for ones tilted upwards.
     * Mostly level ones keep 255. Iris gives packs each quad's own normal. Read as facing up,
     * a vine's top block under a ceiling sent superDuperVanilla's ambient occlusion into the ceiling, drawing it black.
     * Translucent terrain is left out, since its vertex alpha is its own.
     */
    static final int FIRST_ALPHA = 232;

    private SlantedQuads() {}

    /** The mark of a quad that faces no axis, from its winding as DirectionalTerrain reads it; -1 keeps 255. */
    static int alpha(ByteBuffer data, int a, int stride) {
        float[] p = new float[12];
        for (int vertex = 0; vertex < 4; vertex++) {
            for (int axis = 0; axis < 3; axis++) {
                p[vertex * 3 + axis] = data.getFloat(a + vertex * stride + axis * Float.BYTES);
            }
        }
        // The larger of the two triangles' normals (a, b, c and a, c, d, wound as DirectionalTerrain reads them), so a
        // quad with two corners in one place still has one.
        double nx = 0, ny = 0, nz = 0, best = 0;
        for (int triangle = 0; triangle < 2; triangle++) {
            int b = triangle == 0 ? 3 : 6, c = triangle == 0 ? 6 : 9;
            double ux = p[b] - p[0], uy = p[b + 1] - p[1], uz = p[b + 2] - p[2];
            double vx = p[c] - p[0], vy = p[c + 1] - p[1], vz = p[c + 2] - p[2];
            double cx = uy * vz - uz * vy, cy = uz * vx - ux * vz, cz = ux * vy - uy * vx;
            double length = cx * cx + cy * cy + cz * cz;
            if (length > best) {
                best = length;
                nx = cx;
                ny = cy;
                nz = cz;
            }
        }
        if (!(best > 1.0E-12)) {
            return -1;
        }
        double length = Math.sqrt(best);
        ny /= length;
        if (ny > 0.92 || ny < -0.92) {
            return -1;
        }
        int direction = Math.floorMod((int) Math.round(Math.atan2(nz, nx) / (Math.PI / 4.0)), 8);
        return FIRST_ALPHA + (ny > 0.38 ? 8 : 0) + direction;
    }
}
