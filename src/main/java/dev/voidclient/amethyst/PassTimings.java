package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.LoggerFactory;

/**
 * With {@code -Damethyst.debug.passTimings=true}, logs every few seconds how long the GPU spends on each of a shader
 * pack's passes. A mark names everything recorded until the next one.
 */
final class PassTimings {
    static final boolean ENABLED = Boolean.getBoolean("amethyst.debug.passTimings");
    private static final int FRAMES = 6;
    private static final int MARKS = 160;
    private static final long EVERY = 5_000_000_000L;

    private static GpuQueryPool pool;
    private static int frame;
    @SuppressWarnings("unchecked")
    private static final List<String>[] names = new List[FRAMES];
    private static final Map<String, double[]> sums = new LinkedHashMap<>();
    private static int frames;
    private static long logged;
    private static boolean open;

    private PassTimings() {}

    static void begin() {
        if (!ENABLED) return;
        if (pool == null) pool = RenderSystem.getDevice().createTimestampQueryPool(FRAMES * MARKS);
        frame = (frame + 1) % FRAMES;
        if (names[frame] != null) read();
        names[frame] = new ArrayList<>();
        open = true;
    }

    static void mark(String name) {
        if (!ENABLED || !open || names[frame].size() >= MARKS) return;
        RenderSystem.getDevice().createCommandEncoder().writeTimestamp(pool, frame * MARKS + names[frame].size());
        names[frame].add(name);
    }

    /** The same inside a render pass, where only the pass itself can write one. */
    static void mark(RenderPass pass, String name) {
        if (!ENABLED || !open || names[frame].size() >= MARKS) return;
        pass.writeTimestamp(pool, frame * MARKS + names[frame].size());
        names[frame].add(name);
    }

    static void end() {
        if (!ENABLED || !open) return;
        mark("");
        open = false;
    }

    private static void read() {
        var list = names[frame];
        if (list.size() < 2) return;
        var values = pool.getValues(frame * MARKS, list.size());
        for (var value : values) if (value.isEmpty()) return;
        for (int i = 0; i + 1 < list.size(); i++) {
            // NVIDIA's timestamps are in nanoseconds; this is a development tool.
            sums.computeIfAbsent(list.get(i), key -> new double[1])[0] += (values[i + 1].getAsLong() - values[i].getAsLong()) * 1.0e-6;
        }
        frames++;
        long now = System.nanoTime();
        if (logged == 0) logged = now;
        if (now - logged < EVERY) return;
        var text = new StringBuilder("GPU passes over ").append(frames).append(" frames, ms:");
        double total = 0.0;
        for (var entry : sums.entrySet()) {
            double ms = entry.getValue()[0] / frames;
            total += ms;
            text.append(String.format(Locale.ROOT, "\n  %.3f %s", ms, entry.getKey()));
        }
        LoggerFactory.getLogger("Amethyst Renderer").info(text.append(String.format(Locale.ROOT, "\n  %.3f all", total)).toString());
        sums.clear();
        frames = 0;
        logged = now;
    }
}
