package dev.voidclient.amethyst;

import java.nio.ByteBuffer;

/** Texture corner marks in terrain vertices, which shader pack programs read. */
final class SpriteCorners {
    private SpriteCorners() {
    }

    /**
     * Marks which corner of its quad's texture area each vertex is at, in the lowest bit of each texture coordinate:
     * 1 on the right or bottom edge. That moves the coordinate by one unit in the last place, far below a texel.
     * Shader pack programs need it to look up a face's block number inside its own sprite, and for
     * {@code mc_midTexCoord}, which packs use to find the top of a waving plant.
     */
    static void mark(ByteBuffer data, int at, int stride) {
        float minU = Float.MAX_VALUE, maxU = -Float.MAX_VALUE, minV = Float.MAX_VALUE, maxV = -Float.MAX_VALUE;
        for (int vertex = 0; vertex < 4; vertex++) {
            float u = data.getFloat(at + vertex * stride);
            float v = data.getFloat(at + vertex * stride + Float.BYTES);
            minU = Math.min(minU, u);
            maxU = Math.max(maxU, u);
            minV = Math.min(minV, v);
            maxV = Math.max(maxV, v);
        }
        float midU = (minU + maxU) * 0.5F;
        float midV = (minV + maxV) * 0.5F;
        for (int vertex = 0; vertex < 4; vertex++) {
            int u = at + vertex * stride;
            int v = u + Float.BYTES;
            data.putFloat(u, withLowBit(data.getFloat(u), data.getFloat(u) > midU));
            data.putFloat(v, withLowBit(data.getFloat(v), data.getFloat(v) > midV));
        }
    }

    static float withLowBit(float value, boolean set) {
        return Float.intBitsToFloat((Float.floatToRawIntBits(value) & ~1) | (set ? 1 : 0));
    }
}
