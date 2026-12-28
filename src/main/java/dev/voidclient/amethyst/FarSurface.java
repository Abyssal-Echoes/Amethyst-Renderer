package dev.voidclient.amethyst;

/**
 * Simplifies only the outer height field. Each retained patch has exactly the same two
 * triangles as a packed grid face. Fractional edge heights stitch a smaller neighbor to
 * the large face even when the last block of a slope is not divisible by four.
 */
final class FarSurface {
    private final int cells;
    private final int stride;
    private final int[] height;
    private final byte[] ground;
    private final byte[] water;
    private final int sea;
    private final int tolerance;

    FarSurface(TerrainShapes.Tile tile, int step) {
        this(tile, step, null);
    }

    /** @param crowns how high forests stand over the ground at each corner, in blocks, or null */
    FarSurface(TerrainShapes.Tile tile, int step, byte[] crowns) {
        cells = TerrainShapes.SIDE / step;
        stride = cells + 1;
        sea = tile.sea() * 4;
        // The first grid starts at 4096 blocks. Two blocks at that distance
        // subtend about 0.38 pixels at 1080p and a 70 degree vertical FOV.
        tolerance = 8 * step;
        height = new int[stride * stride];
        ground = new byte[cells * cells];
        water = new byte[ground.length];
        for (int z = 0; z <= cells; z++) {
            for (int x = 0; x <= cells; x++) {
                height[z * stride + x] = 4 * (TerrainShapes.height(tile.at(x * step, z * step))
                    + (crowns == null ? 0 : crowns[z * stride + x]));
            }
        }
        for (int z = 0; z < cells; z += 4) {
            for (int x = 0; x < cells; x += 4) {
                split(x, z, 4);
                flood(x, z, 4);
            }
        }
        // Snap large patches first. A half-size patch may itself have a snapped endpoint.
        for (int size = 4; size > 1; size /= 2) {
            for (int z = 0; z < cells; z += size) {
                for (int x = 0; x < cells; x += size) {
                    if (span(x, z, false) != size) continue;
                    int i = z * stride + x;
                    stitch(i, 1, size);
                    stitch(i, stride, size);
                    stitch(i + size, stride, size);
                    stitch(i + size * stride, 1, size);
                }
            }
        }
    }

    int span(int x, int z, boolean wet) {
        return (wet ? water : ground)[z * cells + x];
    }

    int quarterHeight(int x, int z) {
        return height[z * stride + x];
    }

    private void stitch(int i, int delta, int size) {
        int a = height[i], b = height[i + delta * size];
        for (int k = 1; k < size; k++) height[i + k * delta] = a + (b - a) * k / size;
    }

    private void split(int x, int z, int size) {
        if (size == 1 || fits(x, z, size)) {
            ground[z * cells + x] = (byte) size;
            return;
        }
        int half = size / 2;
        split(x, z, half);
        split(x + half, z, half);
        split(x, z + half, half);
        split(x + half, z + half, half);
    }

    private boolean fits(int x, int z, int size) {
        int a = quarterHeight(x, z), b = quarterHeight(x, z + size);
        int c = quarterHeight(x + size, z), d = quarterHeight(x + size, z + size);
        for (int v = 0; v <= size; v++) {
            for (int u = 0; u <= size; u++) {
                int h = quarterHeight(x + u, z + v);
                if ((h < sea) != (a < sea)) return false;
                // The strip's diagonal runs from (0,1) to (1,0), not a bilinear surface.
                int reconstructed = u + v <= size
                    ? a * (size - u - v) + b * v + c * u
                    : d * (u + v - size) + b * (size - u) + c * (size - v);
                if (Math.abs(reconstructed - h * size) > tolerance * size) return false;
            }
        }
        return true;
    }

    // Merge water only if every original cell would have emitted water.
    private boolean flood(int x, int z, int size) {
        boolean wet;
        if (size == 1) {
            wet = quarterHeight(x, z) < sea || quarterHeight(x + 1, z) < sea
                || quarterHeight(x, z + 1) < sea || quarterHeight(x + 1, z + 1) < sea;
        } else {
            int half = size / 2;
            wet = flood(x, z, half) & flood(x + half, z, half)
                & flood(x, z + half, half) & flood(x + half, z + half, half);
            if (wet) {
                water[z * cells + x + half] = 0;
                water[(z + half) * cells + x] = 0;
                water[(z + half) * cells + x + half] = 0;
            }
        }
        if (wet) water[z * cells + x] = (byte) size;
        return wet;
    }
}
