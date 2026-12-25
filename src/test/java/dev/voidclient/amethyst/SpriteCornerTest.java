package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class SpriteCornerTest {
    private static final int STRIDE = 28;

    @Test
    void marksTheFarEdgesOfEachQuadsTextureArea() {
        // A 16-texel sprite at (32, 48) in a 1024 x 512 atlas, vertices in a rotated order.
        float u0 = 32 / 1024F, u1 = 48 / 1024F, v0 = 48 / 512F, v1 = 64 / 512F;
        float[][] uvs = {{u1, v0}, {u1, v1}, {u0, v1}, {u0, v0}};
        var data = ByteBuffer.allocate(4 * STRIDE).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 4; i++) {
            data.putFloat(i * STRIDE + 16, uvs[i][0]);
            data.putFloat(i * STRIDE + 20, uvs[i][1]);
        }
        SpriteCorners.mark(data, 16, STRIDE);
        int[][] expected = {{1, 0}, {1, 1}, {0, 1}, {0, 0}};
        for (int i = 0; i < 4; i++) {
            float u = data.getFloat(i * STRIDE + 16);
            float v = data.getFloat(i * STRIDE + 20);
            assertEquals(expected[i][0], Float.floatToRawIntBits(u) & 1, "u bit of vertex " + i);
            assertEquals(expected[i][1], Float.floatToRawIntBits(v) & 1, "v bit of vertex " + i);
            // The texture coordinate itself moves by far less than a texel of a 16384-texel atlas.
            assertEquals(uvs[i][0], u, 1.0F / 16384 / 64);
            assertEquals(uvs[i][1], v, 1.0F / 16384 / 64);
        }
    }

    @Test
    void lowBitCanBeClearedAgain() {
        float value = 0.375F;
        assertEquals(1, Float.floatToRawIntBits(SpriteCorners.withLowBit(value, true)) & 1);
        assertEquals(value, SpriteCorners.withLowBit(SpriteCorners.withLowBit(value, true), false));
    }
}
