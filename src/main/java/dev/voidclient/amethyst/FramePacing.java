package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.concurrent.locks.Lock;

/**
 * Keeps one frame from doing the work of many. While chunks arrive, the server's packets and the light that comes
 * with them reach the client in bursts, twenty times a second, and the game worked through each burst in one frame.
 * Spread over the next few frames they take as long, but none of those frames stands out.
 */
public final class FramePacing {
    /** At high frame rates each kind of work gets this long a frame; at lower ones, its share of the frame. */
    private static final long PACKET_NANOS = 300_000L;
    private static final long LIGHT_NANOS = 120_000L;
    private static final long LONGEST_FRAME = 100_000_000L;
    /** Packets never wait longer than this: then the whole queue is worked through, as in the game itself. */
    private static final long PACKET_DELAY = 25_000_000L;
    /** Light waits for a frame without a burst of packets, but no longer than this. */
    private static final long LIGHT_DELAY = 8_000_000L;
    /** How long the render thread keeps trying before it queues for a lock like any other thread. */
    private static final long SPIN_NANOS = 2_000_000L;

    // Render thread only.
    private static long frameStart;
    private static long frameNanos;
    private static long packetsEnd;
    private static long packetsWaiting;
    private static boolean packetsLimited;
    private static long lightEnd;
    private static long lastLight;
    private static boolean busy;

    private FramePacing() {}

    /** Before the client works through its packets, once a frame. */
    public static void beginPackets() {
        long now = System.nanoTime();
        frameNanos = frameStart == 0L ? 0L : Math.min(LONGEST_FRAME, now - frameStart);
        frameStart = now;
        packetsEnd = now + Math.max(PACKET_NANOS, frameNanos / 4);
        busy = false;
        packetsLimited = packetsWaiting == 0L || now - packetsWaiting < PACKET_DELAY;
    }

    /** After each packet; returns whether the rest wait for the next frame. The server's packets never do. */
    public static boolean packetsDone(boolean empty) {
        if (!RenderSystem.isOnRenderThread()) {
            return false;
        }
        long now = System.nanoTime();
        busy |= now >= packetsEnd;
        if (empty) {
            packetsWaiting = 0L;
            return false;
        }
        if (!packetsLimited || now < packetsEnd) {
            return false;
        }
        if (packetsWaiting == 0L) {
            packetsWaiting = now;
        }
        return true;
    }

    /** Before the client applies the light it was sent. */
    public static void beginLight() {
        long now = System.nanoTime();
        if (busy && now - lastLight < LIGHT_DELAY) {
            lightEnd = now;
            return;
        }
        lastLight = now;
        lightEnd = now + Math.max(LIGHT_NANOS, frameNanos / 8);
    }

    /** Whether this frame applied enough light. */
    public static boolean lightDone() {
        return System.nanoTime() >= lightEnd;
    }

    /**
     * Takes a lock that threads building chunks hold for some microseconds at a time, over and over. Asleep in the
     * lock's queue, the render thread waited for every thread ahead of it to wake up, copy its mesh and leave, which
     * took milliseconds. Awake, it takes the lock as soon as one of them lets go.
     */
    public static void lock(Lock lock) {
        if (lock.tryLock()) {
            return;
        }
        if (RenderSystem.isOnRenderThread()) {
            long end = System.nanoTime() + SPIN_NANOS;
            do {
                for (int i = 0; i < 32; i++) {
                    Thread.onSpinWait();
                }
                if (lock.tryLock()) {
                    return;
                }
            } while (System.nanoTime() < end);
        }
        lock.lock();
    }
}
