package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Locale;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.slf4j.LoggerFactory;

/**
 * Measures GPU time for parts of the level with timestamp queries. Results are read a few frames late, so the
 * CPU never waits for them. It runs only while the F3 entry is visible or {@code -Damethyst.gpuTimings=true}.
 */
public final class GpuTimings {
    public enum Mark {
        LEVEL_START, TERRAIN_START, TERRAIN_END, DISTANT_END, SOLID_END, TRANSLUCENT_START, TRANSLUCENT_END,
        LEVEL_END
    }

    private static final boolean FORCED = Boolean.getBoolean("amethyst.gpuTimings");
    private static final int MARKS = Mark.values().length;
    private static final int FRAMES = 4;
    /** Seconds over which the shown averages are smoothed. */
    private static final double SMOOTHING = 0.5;

    private static GpuQueryPool pool;
    private static boolean failed;
    private static double nanosPerTick = 1.0;
    private static int frame;
    private static final boolean[][] written = new boolean[FRAMES][MARKS];
    private static final boolean[] recorded = new boolean[FRAMES];
    private static boolean wanted;
    private static long lastLevelStart;
    /** Smoothed milliseconds: frame interval, level, distant, terrain, entities, translucent. */
    private static final double[] average = new double[6];
    private static long lastUpdate;

    private GpuTimings() {}

    /** Called once per frame before the level renders. */
    public static void beginFrame(boolean debugVisible) {
        wanted = (debugVisible || FORCED) && !failed && TerrainBatches.isVulkan();
        if (!wanted) {
            return;
        }
        if (pool == null) {
            try {
                pool = RenderSystem.getDevice().createTimestampQueryPool(FRAMES * MARKS);
                nanosPerTick = timestampPeriod();
            } catch (RuntimeException | LinkageError exception) {
                failed = true;
                wanted = false;
                LoggerFactory.getLogger("Amethyst Renderer").warn("GPU timings are unavailable", exception);
                return;
            }
        }
        frame = (frame + 1) % FRAMES;
        // This slot was written FRAMES frames ago, which is long enough on any normal swap chain.
        if (recorded[frame]) {
            read(frame);
        }
        Arrays.fill(written[frame], false);
        recorded[frame] = false;
    }

    public static void mark(Mark mark) {
        if (!wanted) {
            return;
        }
        RenderSystem.getDevice().createCommandEncoder().writeTimestamp(pool, frame * MARKS + mark.ordinal());
        written[frame][mark.ordinal()] = true;
        recorded[frame] = true;
    }

    private static void read(int slot) {
        var values = pool.getValues(slot * MARKS, MARKS);
        long[] ticks = new long[MARKS];
        for (int i = 0; i < MARKS; i++) {
            if (!written[slot][i]) {
                ticks[i] = -1;
            } else if (values[i].isPresent()) {
                ticks[i] = values[i].getAsLong();
            } else {
                return;
            }
        }
        long now = System.nanoTime();
        double weight = lastUpdate == 0 ? 1.0 : Math.min(1.0, (now - lastUpdate) * 1.0e-9 / SMOOTHING);
        lastUpdate = now;
        int start = Mark.LEVEL_START.ordinal();
        if (ticks[start] >= 0) {
            if (lastLevelStart > 0 && ticks[start] > lastLevelStart) {
                smooth(0, ticks[start] - lastLevelStart, weight);
            }
            lastLevelStart = ticks[start];
        }
        smooth(1, span(ticks, Mark.LEVEL_START, Mark.LEVEL_END), weight);
        smooth(2, span(ticks, Mark.TERRAIN_END, Mark.DISTANT_END), weight);
        smooth(3, span(ticks, Mark.TERRAIN_START, Mark.TERRAIN_END), weight);
        smooth(4, span(ticks, Mark.DISTANT_END, Mark.SOLID_END), weight);
        smooth(5, span(ticks, Mark.TRANSLUCENT_START, Mark.TRANSLUCENT_END), weight);
    }

    private static long span(long[] ticks, Mark from, Mark to) {
        long a = ticks[from.ordinal()];
        long b = ticks[to.ordinal()];
        return a < 0 || b < a ? -1 : b - a;
    }

    private static void smooth(int index, long ticksElapsed, double weight) {
        if (ticksElapsed < 0) {
            return;
        }
        double millis = ticksElapsed * nanosPerTick * 1.0e-6;
        average[index] += (millis - average[index]) * weight;
    }

    /** Milliseconds of GPU time: index 0 frame interval, 1 level, 2 distant, 3 terrain, 4 entities, 5 translucent. */
    public static double average(int index) {
        return average[index];
    }

    public static String debugLine() {
        if (failed) {
            return "GPU timings unavailable";
        }
        if (lastUpdate == 0) {
            return null;
        }
        return String.format(Locale.ROOT, "GPU ms: frame %.2f, level %.2f, terrain %.2f, distant %.2f, entities %.2f, translucent %.2f",
            average[0], average[1], average[3], average[2], average[4], average[5]);
    }

    private static double timestampPeriod() {
        try {
            var vkDevice = findVkDevice(RenderSystem.getDevice());
            if (vkDevice == null) {
                return 1.0;
            }
            try (var stack = MemoryStack.stackPush()) {
                var properties = VkPhysicalDeviceProperties.malloc(stack);
                VK10.vkGetPhysicalDeviceProperties(vkDevice.getPhysicalDevice(), properties);
                float period = properties.limits().timestampPeriod();
                return period > 0 ? period : 1.0;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            LoggerFactory.getLogger("Amethyst Renderer").info("Assuming 1 ns GPU timestamps", exception);
            return 1.0;
        }
    }

    /** The Vulkan device is behind the API's device wrapper, one or two fields deep. */
    private static VkDevice findVkDevice(Object device) throws ReflectiveOperationException {
        for (int depth = 0; depth < 3 && device != null; depth++) {
            try {
                return (VkDevice) device.getClass().getMethod("vkDevice").invoke(device);
            } catch (NoSuchMethodException ignored) {
                Object next = null;
                for (var type = device.getClass(); type != null && next == null; type = type.getSuperclass()) {
                    for (var field : type.getDeclaredFields()) {
                        if (!Modifier.isStatic(field.getModifiers())
                                && field.getType().getName().contains("Backend")) {
                            field.setAccessible(true);
                            next = field.get(device);
                            break;
                        }
                    }
                }
                device = next;
            }
        }
        return null;
    }

    public static void close() {
        if (pool != null) {
            pool.close();
            pool = null;
        }
        Arrays.stream(written).forEach(row -> Arrays.fill(row, false));
        Arrays.fill(recorded, false);
        lastLevelStart = 0;
    }
}
