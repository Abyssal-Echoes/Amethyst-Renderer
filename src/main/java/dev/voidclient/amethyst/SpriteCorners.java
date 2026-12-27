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
     * multiplied into the color it cannot be told from the biome's tint. The three bits above those say which block the
     * quad belongs to, for {@code at_midBlock}: with colored lights, packs note each block's place by its center. The
     * coordinates only move inwards, by a few hundredths of a texel, so no pixel on an edge reads the sprite beside
     * its own.
     *
     * @param brightness 8 bits for each corner, the first lowest; 0 counts as 255
     * @param position where the first corner's position is; the others follow in the same stride
     */
    static void mark(ByteBuffer data, int at, int stride, int brightness, int position) {
        mark(data, at, stride);
        for (int vertex = 0; vertex < 4; vertex++) {
            int u = at + vertex * stride, value = brightness >>> 8 * vertex & 255;
            if (value == 0) value = 255;
            int block = block(data, position, stride, vertex);
            data.putInt(u, withBits(data.getInt(u), value >> 4 | (block & 7) << 4));
            data.putInt(u + Float.BYTES, withBits(data.getInt(u + Float.BYTES), value & 15 | block >> 3 << 4));
        }
    }

    /**
     * How far the quad's block is from the one a corner's position rounds down to, on each axis: 0 to 3 stand for -2 to
     * 1, two bits each. The quad's block holds its middle, moved a little against the way the quad faces.
     */
    static int block(ByteBuffer data, int position, int stride, int vertex) {
        float[] a = new float[3], b = new float[3], middle = new float[3];
        for (int axis = 0; axis < 3; axis++) {
            int at = position + axis * Float.BYTES;
            float first = data.getFloat(at), second = data.getFloat(at + stride), third = data.getFloat(at + 2 * stride),
                fourth = data.getFloat(at + 3 * stride);
            a[axis] = third - first;
            b[axis] = fourth - second;
            middle[axis] = (first + second + third + fourth) * 0.25F;
        }
        float x = a[1] * b[2] - a[2] * b[1], y = a[2] * b[0] - a[0] * b[2], z = a[0] * b[1] - a[1] * b[0];
        float length = (float) Math.sqrt(x * x + y * y + z * z), back = length > 0.0F ? -0.01F / length : 0.0F;
        float[] normal = {x, y, z};
        int bits = 0;
        for (int axis = 0; axis < 3; axis++) {
            int block = (int) Math.floor(middle[axis] + normal[axis] * back);
            int corner = (int) Math.floor(data.getFloat(position + vertex * stride + axis * Float.BYTES));
            bits |= Math.clamp(block - corner, -2, 1) + 2 << 2 * axis;
        }
        return bits;
    }

    /** Puts seven bits above the lowest one, moving a coordinate marked as a right or bottom edge down, others up. */
    static int withBits(int coordinate, int bits) {
        int edge = coordinate & 1, moved = coordinate & ~255 | bits << 1 | edge;
        if (edge == 1 && moved > coordinate) return moved - 256;
        // The lowest bit was cleared, which can itself have moved the coordinate down by one.
        return edge == 0 && moved <= coordinate && moved != coordinate ? moved + 256 : moved;
    }

    static float withLowBit(float value, boolean set) {
        return Float.intBitsToFloat((Float.floatToRawIntBits(value) & ~1) | (set ? 1 : 0));
    }
}
