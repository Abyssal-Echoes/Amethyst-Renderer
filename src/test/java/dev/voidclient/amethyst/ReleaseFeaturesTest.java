package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import dev.voidclient.upscale.UpscalerConfig;
import dev.voidclient.upscale.UpscalerConfig.Preset;
import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ReleaseFeaturesTest {
    @Test void selectsDlssByCardInsteadOfFrameGeneration() {
        for (String card : new String[] {"GeForce RTX 2060", "NVIDIA GeForce RTX 3080 Ti",
                "NVIDIA GeForce RTX 4090 Laptop GPU", "AMD Radeon RX 5070", "Unknown"}) {
            assertEquals(Preset.K, UpscalerConfig.forDevice(card));
        }
        assertEquals(Preset.M, UpscalerConfig.forDevice("NVIDIA GeForce RTX 5070"));
        assertEquals(Preset.M, UpscalerConfig.forDevice("GeForce RTX 5050 Laptop GPU"));
    }

    private static LodMesher.Mesh surface(int y, int level, float humidity, boolean trees, BitSet covered) {
        short[] samples = new short[129 * 129];
        Arrays.fill(samples, TerrainShapes.sample(y, 0, humidity));
        return new SurfaceLod().add(new SurfaceLod.Grid(), new TerrainShapes.Tile(samples, 63),
            new VoxelLod.Key(level, -1, 0), covered, LodMesher.empty(), -64, 1, false, trees);
    }

    @Test void treeCoverIsStableAndRespectsTerrain() {
        for (int level = 0; level <= 3; level++) {
            var mask = new BitSet();
            var plain = surface(79, level, 0.75f, false, mask);
            var woods = surface(79, level, 0.75f, true, mask);
            assertTrue(woods.count() > plain.count());
            assertTrue(woods.maxY() > plain.maxY());
            assertArrayEquals(woods.quads(), surface(79, level, 0.75f, true, mask).quads());
            assertArrayEquals(surface(41, level, 1, false, mask).quads(), surface(41, level, 1, true, mask).quads());
            assertArrayEquals(surface(79, level, -1, false, mask).quads(), surface(79, level, -1, true, mask).quads());
            mask.set(0, (8 << level) * (8 << level));
            assertEquals(0, surface(79, level, 1, true, mask).count());
            mask.clear(0);
            var mixed = surface(79, level, 1, true, mask);
            for (int i = 0; i < mixed.quads().length; i += 4) {
                int a = mixed.quads()[i];
                assertTrue((a & 127) < (16 >> level));
                assertTrue(((a >>> 16) & 127) < (16 >> level));
            }
        }
    }

    @Test void backgroundLoaderRunsGpuWorkOnlyOnThePumpingThread() {
        var main = Thread.currentThread();
        try (var job = new PackBuild()) {
            var thread = new AtomicReference<Thread>();
            job.start(() -> job.upload(() -> thread.set(Thread.currentThread())));
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (!job.advance() && System.nanoTime() < deadline) Thread.onSpinWait();
            assertSame(main, thread.get());
            assertTrue(job.completed());
        }
    }

    @Test void cancelledBuildCannotUploadOrBecomeActive() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var ran = new AtomicBoolean();
        var job = new PackBuild();
        try (job) {
            job.start(() -> {
                entered.countDown();
                try {
                    job.upload(() -> ran.set(true));
                } catch (CancellationException | CompletionException cancelled) {
                    // Cancellation before enqueue and cancellation on the render thread are both legal.
                }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            job.cancel();
            assertFalse(job.completed());
        }
        assertFalse(ran.get());
        assertFalse(job.completed());
    }
}
