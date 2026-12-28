package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import java.util.Arrays;
import java.util.Locale;
import org.slf4j.LoggerFactory;

/**
 * Finds out which of two ways to draw the same picture is quicker for this shader pack on this graphics card, by timing
 * both. Every so often it takes turns between them for a moment, frame by frame, so a turning view counts for both alike.
 */
final class QuickerWay implements AutoCloseable {
    private static final int SLOTS = 6;
    /** Frames of each way in one comparison. */
    private static final int ROUNDS = 40;
    private static final long PAUSE = 20_000_000_000L;
    /** For tests: "first" or "second" always takes that way. */
    private static final String FORCED = System.getProperty("amethyst.debug.quickerWay", "");

    private final String name;
    private GpuQueryPool pool;
    private boolean failed;
    private int slot;
    /** 0 for an unused slot, else 1 or 2 for the way timed in it. */
    private final int[] timed = new int[SLOTS];
    private final double[] sums = new double[2];
    private final int[] counts = new int[2];
    private int turn;
    private boolean comparing = true;
    private long next;
    private boolean second;
    private boolean logged;

    QuickerWay(String name) {
        this.name = name;
    }

    /** Whether to draw this frame the second way. Call {@link #end} once it is recorded. */
    boolean beginSecond() {
        if (!FORCED.isEmpty()) return FORCED.equals("second");
        if (failed) return false;
        long now = System.nanoTime();
        if (!comparing && now >= next) {
            comparing = true;
            sums[0] = sums[1] = 0.0;
            counts[0] = counts[1] = 0;
        }
        slot = (slot + 1) % SLOTS;
        read(now);
        if (!comparing) return second;
        try {
            if (pool == null) pool = RenderSystem.getDevice().createTimestampQueryPool(SLOTS * 2);
            RenderSystem.getDevice().createCommandEncoder().writeTimestamp(pool, slot * 2);
        } catch (RuntimeException | LinkageError exception) {
            failed = true;
            return false;
        }
        turn ^= 1;
        timed[slot] = turn + 1;
        return turn == 1;
    }

    void end() {
        if (failed || timed[slot] == 0) return;
        RenderSystem.getDevice().createCommandEncoder().writeTimestamp(pool, slot * 2 + 1);
    }

    /** Takes in what the slot timed some frames ago, before it is used again. */
    private void read(long now) {
        int way = timed[slot] - 1;
        if (way < 0) return;
        timed[slot] = 0;
        var values = pool.getValues(slot * 2, 2);
        if (values[0].isEmpty() || values[1].isEmpty() || !comparing) return;
        double ticks = values[1].getAsLong() - values[0].getAsLong();
        if (ticks < 0.0) return;
        sums[way] += ticks;
        if (++counts[way] < ROUNDS || counts[1 - way] < ROUNDS) return;
        double first = sums[0] / counts[0], other = sums[1] / counts[1];
        // The way in use stays unless the other is clearly quicker.
        boolean choice = second ? other < first * 1.03 : other < first * 0.97;
        if (choice != second || !logged) {
            LoggerFactory.getLogger("Amethyst Renderer").info(String.format(Locale.ROOT,
                "%s: %s (takes %.0f%% of the time of the other way)", name, choice ? "depth first" : "in one go",
                100.0 * (choice ? other / first : first / other)));
        }
        logged = true;
        second = choice;
        comparing = false;
        next = now + PAUSE;
    }

    @Override
    public void close() {
        if (pool != null) pool.close();
        pool = null;
        Arrays.fill(timed, 0);
    }
}
