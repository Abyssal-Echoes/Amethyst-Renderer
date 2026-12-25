package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class SlantedNormalTest {
    private static final int STRIDE = 28;

    private static int mark(float[]... corners) {
        var data = ByteBuffer.allocate(STRIDE * 4).order(ByteOrder.nativeOrder());
        for (int vertex = 0; vertex < 4; vertex++) {
            for (int axis = 0; axis < 3; axis++) {
                data.putFloat(vertex * STRIDE + axis * Float.BYTES, corners[vertex][axis]);
            }
        }
        return SlantedQuads.alpha(data, 0, STRIDE);
    }

    @Test
    void crossPlaneFacesItsDiagonal() {
        // A plant plane from the north-west corner to the south-east one, wound so it faces south-west (-x, +z).
        float lo = 0.15F, hi = 0.85F;
        int alpha = mark(new float[] {lo, 1, lo}, new float[] {lo, 0, lo}, new float[] {hi, 0, hi},
            new float[] {hi, 1, hi});
        // Facing -x +z is 135 degrees from +x towards +z: direction 3.
        assertEquals(SlantedQuads.FIRST_ALPHA + 3, alpha);
        // The same plane wound the other way faces north-east: direction 7.
        alpha = mark(new float[] {hi, 1, hi}, new float[] {hi, 0, hi}, new float[] {lo, 0, lo},
            new float[] {lo, 1, lo});
        assertEquals(SlantedQuads.FIRST_ALPHA + 7, alpha);
    }

    @Test
    void tiltedAndLevelQuads() {
        // A rail going up towards +x faces up and towards -x: tilted, direction 4.
        int alpha = mark(new float[] {0, 0, 0}, new float[] {0, 0, 1}, new float[] {1, 1, 1},
            new float[] {1, 1, 0});
        assertEquals(SlantedQuads.FIRST_ALPHA + 8 + 4, alpha);
        // Nearly level quads keep the old mark.
        alpha = mark(new float[] {0, 0, 0}, new float[] {0, 0.05F, 1}, new float[] {1, 0.05F, 1},
            new float[] {1, 0, 0});
        assertEquals(-1, alpha);
    }
}
