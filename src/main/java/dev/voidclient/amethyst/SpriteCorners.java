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

    /**
     * As {@link #mark(ByteBuffer, int, int)}, and keeps how bright the game's corner shading left each corner in the
     * next four bits of both coordinates: many packs want it apart from the color ({@code separateAo}), and once
     * multiplied into the color it cannot be told from the biome's tint. The coordinates only move inwards, by less than
     * a hundredth of a texel, so no pixel on an edge reads the sprite beside its own.
     *
     * @param brightness 8 bits for each corner, the first lowest; 0 counts as 255
     */
    static void mark(ByteBuffer data, int at, int stride, int brightness) {
        mark(data, at, stride);
        for (int vertex = 0; vertex < 4; vertex++) {
            int u = at + vertex * stride, value = brightness >>> 8 * vertex & 255;
            if (value == 0) value = 255;
            data.putInt(u, withBits(data.getInt(u), value >> 4));
            data.putInt(u + Float.BYTES, withBits(data.getInt(u + Float.BYTES), value & 15));
        }
    }

    /** Puts four bits above the lowest one, moving a coordinate marked as a right or bottom edge down, others up. */
    static int withBits(int coordinate, int bits) {
        int edge = coordinate & 1;
        return (coordinate & ~31) + (edge == 1 ? -32 : 32) | bits << 1 | edge;
    }

    static float withLowBit(float value, boolean set) {
        return Float.intBitsToFloat((Float.floatToRawIntBits(value) & ~1) | (set ? 1 : 0));
    }
}
