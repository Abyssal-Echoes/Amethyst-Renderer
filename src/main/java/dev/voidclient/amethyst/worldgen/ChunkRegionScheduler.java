package dev.voidclient.amethyst.worldgen;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Runs jobs that each read and write a square of chunks. Jobs whose squares share no chunk run at the same time on
 * the executor; a job whose square overlaps a running one waits for it. Waiting jobs start in the order they were
 * submitted: a chunk an earlier waiting job needs is held back from later ones, so a busy area can't starve a job.
 * It never blocks a thread to wait.
 */
public final class ChunkRegionScheduler {
    private final Executor executor;
    private final LongOpenHashSet busy = new LongOpenHashSet();
    // Union of all waiting footprints. Only touched under the scheduler lock, just like busy.
    private final LongOpenHashSet reserved = new LongOpenHashSet();
    private final ArrayDeque<Job<?>> waiting = new ArrayDeque<>();
    private int running;
    private long started;

    public ChunkRegionScheduler(Executor executor) {
        this.executor = executor;
    }

    /**
     * Runs {@code work} once no running job uses a chunk within {@code radius} of the given chunk. The returned
     * future completes when the future that {@code work} returns does; the chunks stay held until then.
     */
    public <T> CompletableFuture<T> submit(int chunkX, int chunkZ, int radius, Supplier<CompletableFuture<T>> work) {
        var job = new Job<>(chunkX, chunkZ, radius, work);
        boolean start;
        synchronized (this) {
            start = free(job);
            if (start) {
                hold(job);
            } else {
                waiting.addLast(job);
                reserve(job);
            }
        }
        if (start) {
            launch(job);
        }
        return job.result;
    }

    /** Jobs running now, and jobs waiting for their chunks. */
    public synchronized int running() {
        return running;
    }

    public synchronized int waiting() {
        return waiting.size();
    }

    /** Jobs started since this scheduler was made. */
    public synchronized long started() {
        return started;
    }

    private void reserve(Job<?> job) {
        for (int z = job.z - job.radius; z <= job.z + job.radius; z++) {
            for (int x = job.x - job.radius; x <= job.x + job.radius; x++) {
                reserved.add(key(x, z));
            }
        }
    }

    private boolean free(Job<?> job) {
        for (int z = job.z - job.radius; z <= job.z + job.radius; z++) {
            for (int x = job.x - job.radius; x <= job.x + job.radius; x++) {
                long key = key(x, z);
                if (busy.contains(key) || reserved.contains(key)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void hold(Job<?> job) {
        for (int z = job.z - job.radius; z <= job.z + job.radius; z++) {
            for (int x = job.x - job.radius; x <= job.x + job.radius; x++) {
                busy.add(key(x, z));
            }
        }
        running++;
        started++;
    }

    private void release(Job<?> job) {
        List<Job<?>> ready;
        synchronized (this) {
            boolean overlapsWaiter = false;
            for (int z = job.z - job.radius; z <= job.z + job.radius; z++) {
                for (int x = job.x - job.radius; x <= job.x + job.radius; x++) {
                    long key = key(x, z);
                    busy.remove(key);
                    if (!overlapsWaiter && !waiting.isEmpty()) overlapsWaiter = reserved.contains(key);
                }
            }
            running--;
            if (!overlapsWaiter) return;
            ready = new ArrayList<>();
            // Rebuild in FIFO order so a later job can never claim an earlier waiter's chunks.
            reserved.clear();
            for (var iterator = waiting.iterator(); iterator.hasNext(); ) {
                var next = iterator.next();
                if (free(next)) {
                    iterator.remove();
                    hold(next);
                    ready.add(next);
                } else {
                    reserve(next);
                }
            }
        }
        for (var next : ready) {
            launch(next);
        }
    }

    private void launch(Job<?> job) {
        try {
            executor.execute(() -> run(job));
        } catch (RejectedExecutionException shuttingDown) {
            run(job);
        }
    }

    private <T> void run(Job<T> job) {
        CompletableFuture<T> future;
        try {
            future = job.work.get();
        } catch (Throwable error) {
            release(job);
            job.result.completeExceptionally(error);
            return;
        }
        future.whenComplete((value, error) -> {
            release(job);
            if (error != null) {
                job.result.completeExceptionally(error);
            } else {
                job.result.complete(value);
            }
        });
    }

    private static long key(int x, int z) {
        return (long) x & 0xFFFFFFFFL | ((long) z & 0xFFFFFFFFL) << 32;
    }

    private static final class Job<T> {
        final int x;
        final int z;
        final int radius;
        final Supplier<CompletableFuture<T>> work;
        final CompletableFuture<T> result = new CompletableFuture<>();

        Job(int x, int z, int radius, Supplier<CompletableFuture<T>> work) {
            this.x = x;
            this.z = z;
            this.radius = radius;
            this.work = work;
        }
    }
}
