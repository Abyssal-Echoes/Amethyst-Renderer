package dev.voidclient.amethyst.worldgen;

import dev.voidclient.amethyst.GameWorldgen;
import net.minecraft.SharedConstants;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

/** Factor a regular grid into three axes. Every XZ column in an octave shares the exact same Y samples. */
public final class NoiseVolume {
    public interface Source {
        NoiseVolume amethyst$lattice();
        double amethyst$wrap(double coordinate);
    }

    public interface Smear {
        double amethyst$fudge(double coordinate, double fraction);
    }

    private static final boolean DISABLED = Boolean.getBoolean("amethyst.vanillaNoise");
    private static final ThreadLocal<Axis> AXIS = ThreadLocal.withInitial(Axis::new);
    private final byte[] permutation;
    private final double ox, oy, oz;
    // Duplicate the first triplet at the end so adjacent Z corners always share one base index.
    private final float[] gradients = new float[3 * 257];

    public NoiseVolume(byte[] permutation, double ox, double oy, double oz) {
        this.permutation = permutation;
        this.ox = ox;
        this.oy = oy;
        this.oz = oz;
    }

    public void gradient(int index, int x, int y, int z) {
        gradients[3 * index] = x;
        gradients[3 * index + 1] = y;
        gradients[3 * index + 2] = z;
        if (index == 0) System.arraycopy(gradients, 0, gradients, 768, 3);
    }

    public static boolean enabled(DensityVolume volume, double xzScale, double yScale) {
        return !DISABLED && !SharedConstants.DEBUG_ENABLE_FARLANDS
            && Double.isFinite(xzScale) && Double.isFinite(yScale) && volume.sizeY() > 1 && volume.sizeY() <= 4096
            && volume.sizeX() * volume.sizeZ() >= 4 && ParallelGeneration.terrainEnabled();
    }

    private static final class Axis {
        int[] cell = new int[64];
        float[] weight = new float[64];
        float[] distance = new float[64];

        void reserve(int n) {
            if (n <= cell.length) return;
            cell = new int[n];
            weight = new float[n];
            distance = new float[n];
        }
    }

    public void add(Source noise, Smear smear, DensityBuffer output, DensityVolume volume,
                    double horizontalScale, double verticalScale, float amplitude) {
        int height = volume.sizeY();
        Axis y = AXIS.get();
        y.reserve(height);
        for (int i = 0; i < height; i++) {
            double raw = volume.blockY(i) * verticalScale;
            double coord = noise.amethyst$wrap(raw) + oy;
            int cell = Mth.floor(coord);
            double f = coord - cell;
            y.cell[i] = cell;
            y.weight[i] = Mth.smoothstep((float) f);
            y.distance[i] = smear == null ? (float) f : (float) (f - smear.amethyst$fudge(raw, f));
        }

        int stepX = GameWorldgen.VOLUME_Z_FIRST ? volume.sizeZ() * height : height;
        int stepZ = GameWorldgen.VOLUME_Z_FIRST ? height : volume.sizeX() * height;
        for (int iz = 0; iz < volume.sizeZ(); iz++) {
            double z = noise.amethyst$wrap(volume.blockZ(iz) * horizontalScale) + oz;
            int cz = Mth.floor(z);
            float dz = (float) (z - cz);
            float wz = Mth.smoothstep(dz);
            for (int ix = 0; ix < volume.sizeX(); ix++) {
                double x = noise.amethyst$wrap(volume.blockX(ix) * horizontalScale) + ox;
                int cx = Mth.floor(x);
                float dx = (float) (x - cx);
                column(output, ix * stepX + iz * stepZ, y, height, cx, cz, dx, dz, Mth.smoothstep(dx), wz, amplitude);
            }
        }
    }

    private int pair(int xy, int z) {
        return 3 * ((permutation[xy & 255] + z) & 255);
    }

    private void column(DensityBuffer output, int start, Axis y, int height, int cx, int cz,
                        float dx, float dz, float wx, float wz, float amplitude) {
        int left = permutation[cx & 255];
        int right = permutation[(cx + 1) & 255];
        float[] g = gradients;
        int i = 0;
        while (i < height) {
            int cy = y.cell[i];
            int a = pair(left + cy, cz), b = pair(right + cy, cz);
            int c = pair(left + cy + 1, cz), d = pair(right + cy + 1, cz);
            // Keep the horizontal dot products separate. Reassociating even one multiply or add changes
            // interpolated densities at the zero crossing.
            float a0 = g[a] * dx + g[a + 2] * dz;
            float b0 = g[b] * (dx - 1) + g[b + 2] * dz;
            float c0 = g[c] * dx + g[c + 2] * dz;
            float d0 = g[d] * (dx - 1) + g[d + 2] * dz;
            float a1 = g[a + 3] * dx + g[a + 5] * (dz - 1);
            float b1 = g[b + 3] * (dx - 1) + g[b + 5] * (dz - 1);
            float c1 = g[c + 3] * dx + g[c + 5] * (dz - 1);
            float d1 = g[d + 3] * (dx - 1) + g[d + 5] * (dz - 1);
            do {
                float dy = y.distance[i];
                float value = Mth.lerp3(wx, y.weight[i], wz,
                    a0 + g[a + 1] * dy, b0 + g[b + 1] * dy, c0 + g[c + 1] * (dy - 1), d0 + g[d + 1] * (dy - 1),
                    a1 + g[a + 4] * dy, b1 + g[b + 4] * dy, c1 + g[c + 4] * (dy - 1), d1 + g[d + 4] * (dy - 1));
                output.addTo(start + i, amplitude * value);
                i++;
            } while (i < height && y.cell[i] == cy);
        }
    }
}
