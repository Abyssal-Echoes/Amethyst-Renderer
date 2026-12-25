package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import net.minecraft.client.Minecraft;
import org.slf4j.LoggerFactory;

/**
 * For development only: records every frame of the world, before the HUD, at half size, without making the game
 * wait for the GPU. Screenshots wait for each frame to finish, which hides faults where the CPU changes data the GPU
 * is still reading; this keeps several frames in flight as in normal play. Off unless
 * {@code -Damethyst.debug.record=start,seconds} is given. Writes {@code record.raw} (RGB, rows top first) and
 * {@code record.txt} (size, then each frame's time in seconds) into the game folder.
 */
public final class FrameRecorder {
    private static final double[] SPEC = parse(System.getProperty("amethyst.debug.record", ""));
    private static final int BUFFERS = 8;
    private static final ArrayDeque<GpuBuffer> FREE = new ArrayDeque<>();
    private static final List<GpuBuffer> ALL = new ArrayList<>();
    private static final LinkedBlockingQueue<Object[]> QUEUE = new LinkedBlockingQueue<>();
    private static int width;
    private static int height;
    private static int frames;
    private static int skipped;
    private static boolean done;
    private static Thread writer;

    private FrameRecorder() {}

    private static double[] parse(String text) {
        if (text.isBlank()) return new double[0];
        String[] parts = text.split(",");
        return new double[] {Double.parseDouble(parts[0].trim()), Double.parseDouble(parts[1].trim())};
    }

    /** Called once the world, hand and shader pack are drawn, before the HUD. */
    public static void frame() {
        if (SPEC.length == 0 || done) return;
        double elapsed = DevShots.elapsed();
        if (elapsed < SPEC[0]) return;
        if (elapsed > SPEC[0] + SPEC[1]) {
            done = true;
            QUEUE.add(new Object[0]);
            LoggerFactory.getLogger("Amethyst Dev Shots").info("Recorded {} frames, skipped {}", frames, skipped);
            return;
        }
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        var texture = target.getColorTexture();
        if (texture == null) return;
        if (writer == null) {
            width = target.width;
            height = target.height;
            startWriter();
        }
        if (target.width != width || target.height != height) return;
        if (FREE.isEmpty() && ALL.size() < BUFFERS) {
            var buffer = RenderSystem.getDevice().createBuffer(() -> "Amethyst frame recorder",
                GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, (long) width * height * 4);
            ALL.add(buffer);
            FREE.add(buffer);
        }
        var buffer = FREE.poll();
        if (buffer == null) {
            skipped++;
            return;
        }
        double time = elapsed;
        RenderSystem.getDevice().createCommandEncoder().copyTextureToBuffer(texture, buffer, 0L,
            () -> read(buffer, time), 0);
    }

    private static void read(GpuBuffer buffer, double time) {
        int w = width / 2;
        int h = height / 2;
        byte[] rgb = new byte[w * h * 3];
        try (var view = buffer.map(true, false)) {
            var data = view.data();
            for (int y = 0; y < h; y++) {
                int row = (height - 1 - y * 2) * width;
                int out = y * w * 3;
                for (int x = 0; x < w; x++) {
                    int at = (row + x * 2) * 4;
                    rgb[out++] = data.get(at);
                    rgb[out++] = data.get(at + 1);
                    rgb[out++] = data.get(at + 2);
                }
            }
        }
        FREE.add(buffer);
        frames++;
        QUEUE.add(new Object[] {rgb, time});
    }

    private static void startWriter() {
        var folder = Minecraft.getInstance().gameDirectory.toPath();
        writer = new Thread(() -> {
            var times = new StringBuilder((width / 2) + " " + (height / 2) + "\n");
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(folder.resolve("record.raw")), 1 << 22)) {
                while (true) {
                    Object[] item = QUEUE.take();
                    if (item.length == 0) break;
                    out.write((byte[]) item[0]);
                    times.append(String.format(Locale.ROOT, "%.4f%n", (double) item[1]));
                }
            } catch (IOException | InterruptedException exception) {
                LoggerFactory.getLogger("Amethyst Dev Shots").warn("Frame recorder stopped", exception);
            }
            try {
                Files.writeString(folder.resolve("record.txt"), times);
            } catch (IOException ignored) {
            }
        }, "Amethyst frame recorder");
        writer.setDaemon(true);
        writer.start();
    }
}
