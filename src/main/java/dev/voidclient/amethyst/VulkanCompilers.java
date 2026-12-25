package dev.voidclient.amethyst;

import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** The threads that compile Vulkan pipelines. */
public final class VulkanCompilers {
    private static final ThreadPoolExecutor POOL = pool();

    private VulkanCompilers() {}

    private static ThreadPoolExecutor pool() {
        int workers = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 3);
        var pool = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            Thread.ofPlatform().daemon().name("Amethyst Vulkan compiler ", 0).stackSize(4L << 20).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public static Executor executor() {
        return POOL;
    }

    /** Lets running compilations end, and drops waiting ones: the device they use is about to be destroyed. */
    public static void stop() {
        POOL.getQueue().clear();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (POOL.getActiveCount() > 0 && System.nanoTime() < until) LockSupport.parkNanos(1_000_000L);
    }
}
