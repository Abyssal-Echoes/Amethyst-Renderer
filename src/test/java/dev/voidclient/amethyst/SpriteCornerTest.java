package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void keepsTheBrightnessAndStaysInsideTheSprite() {
        float low = 32 / 1024F, high = 48 / 1024F;
        var data = ByteBuffer.allocate(4 * STRIDE).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 4; i++) {
            data.putFloat(i * STRIDE + 16, i < 2 ? low : high);
            data.putFloat(i * STRIDE + 20, i % 2 == 0 ? low : high);
        }
        int[] brightness = {255, 51, 128, 0};
        SpriteCorners.mark(data, 16, STRIDE, 255 | 51 << 8 | 128 << 16, 0);
        for (int i = 0; i < 4; i++) {
            int u = data.getInt(i * STRIDE + 16), v = data.getInt(i * STRIDE + 20);
            assertEquals(brightness[i] == 0 ? 255 : brightness[i], (u >> 1 & 15) << 4 | v >> 1 & 15);
            assertEquals(i < 2 ? 0 : 1, u & 1);
            assertEquals(i % 2, v & 1);
            for (int bits : new int[] {u, v}) {
                float at = Float.intBitsToFloat(bits);
                assertTrue(at >= low && at <= high);
                assertEquals((bits & 1) == 1 ? high : low, at, 0.05F / 2048);
            }
        }
    }

    @Test
    void keepsTheBlockOfAQuad() {
        // Block 3, 5, 15: its top face, and one of a torch's planes, which ends on the block's borders.
        float[][][] quads = {{{3, 6, 15}, {3, 6, 16}, {4, 6, 16}, {4, 6, 15}},
            {{3.4375F, 6, 15}, {3.4375F, 5, 15}, {3.4375F, 5, 16}, {3.4375F, 6, 16}}};
        for (var quad : quads) {
            var data = ByteBuffer.allocate(4 * STRIDE).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 4; i++) {
                for (int axis = 0; axis < 3; axis++) data.putFloat(i * STRIDE + axis * 4, quad[i][axis]);
                data.putFloat(i * STRIDE + 16, i < 2 ? 0.25F : 0.5F);
                data.putFloat(i * STRIDE + 20, i % 2 == 0 ? 0.25F : 0.5F);
            }
            SpriteCorners.mark(data, 16, STRIDE, -1, 0);
            for (int i = 0; i < 4; i++) {
                int bits = data.getInt(i * STRIDE + 16) >> 5 & 7 | (data.getInt(i * STRIDE + 20) >> 5 & 7) << 3;
                assertEquals(3, (int) Math.floor(quad[i][0]) + (bits & 3) - 2);
                assertEquals(5, (int) Math.floor(quad[i][1]) + (bits >> 2 & 3) - 2);
                assertEquals(15, (int) Math.floor(quad[i][2]) + (bits >> 4 & 3) - 2);
                assertEquals(255, (data.getInt(i * STRIDE + 16) >> 1 & 15) << 4 | data.getInt(i * STRIDE + 20) >> 1 & 15);
            }
        }
    }

    @Test
    void lowBitCanBeClearedAgain() {
        float value = 0.375F;
        assertEquals(1, Float.floatToRawIntBits(SpriteCorners.withLowBit(value, true)) & 1);
        assertEquals(value, SpriteCorners.withLowBit(SpriteCorners.withLowBit(value, true), false));
    }
}
