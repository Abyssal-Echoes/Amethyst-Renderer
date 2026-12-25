package dev.voidclient.amethyst.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ChunkRegionSchedulerTest {
    @Test
    void reservationsSurviveUnrelatedReleasesAndOverlappingWaiters() {
        var scheduler = new ChunkRegionScheduler(Runnable::run);
        var first = new CompletableFuture<Void>();
        var middle = new CompletableFuture<Void>();
        var last = new CompletableFuture<Void>();
        var starts = new ArrayList<Integer>();
        scheduler.submit(0, 0, 1, () -> first);
        scheduler.submit(2, 0, 1, () -> {
            starts.add(2);
            return middle;
        });
        // This job overlaps the waiting job but not the running job.
        scheduler.submit(4, 0, 1, () -> {
            starts.add(4);
            return last;
        });
        scheduler.submit(-10, -10, 2, () -> CompletableFuture.completedFuture(null));
        assertEquals(2, scheduler.waiting());
        assertTrue(starts.isEmpty());
        first.complete(null);
        assertEquals(List.of(2), starts);
        middle.complete(null);
        assertEquals(List.of(2, 4), starts);
        last.complete(null);
        assertEquals(0, scheduler.running());
        assertEquals(0, scheduler.waiting());
        assertTrue(scheduler.submit(3, 0, 1, () -> CompletableFuture.completedFuture(null)).isDone());
    }

    @Test
    void overlappingSquaresNeverRunTogether() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            var scheduler = new ChunkRegionScheduler(pool);
            var owners = new ConcurrentHashMap<Long, Integer>();
            var clashes = new AtomicInteger();
            var concurrent = new AtomicInteger();
            var peak = new AtomicInteger();
            var random = new Random(7);
            List<CompletableFuture<Integer>> all = new ArrayList<>();
            for (int job = 0; job < 4000; job++) {
                int id = job;
                int x = random.nextInt(24);
                int z = random.nextInt(24);
                all.add(scheduler.submit(x, z, 1, () -> {
                    int now = concurrent.incrementAndGet();
                    peak.accumulateAndGet(now, Math::max);
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            if (owners.putIfAbsent(key(x + dx, z + dz), id) != null) clashes.incrementAndGet();
                        }
                    }
                    Thread.onSpinWait();
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            owners.remove(key(x + dx, z + dz), id);
                        }
                    }
                    concurrent.decrementAndGet();
                    return CompletableFuture.completedFuture(id);
                }));
            }
            CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
            assertEquals(0, clashes.get());
            assertTrue(peak.get() > 1, "jobs far apart should run at the same time");
            assertEquals(0, scheduler.running());
            assertEquals(0, scheduler.waiting());
            for (int i = 0; i < all.size(); i++) assertEquals(i, all.get(i).get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void distantJobsDoNotWaitForEachOther() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            var scheduler = new ChunkRegionScheduler(pool);
            var release = new CountDownLatch(1);
            var first = scheduler.submit(0, 0, 1, () -> CompletableFuture.supplyAsync(() -> {
                await(release);
                return 1;
            }, pool));
            // Overlaps the first, so it waits; the distant one must not queue behind it.
            var blocked = scheduler.submit(2, 0, 1, () -> CompletableFuture.completedFuture(2));
            var distant = scheduler.submit(3, 3, 1, () -> CompletableFuture.completedFuture(3));
            assertEquals(3, distant.get(5, TimeUnit.SECONDS));
            assertFalse(blocked.isDone());
            release.countDown();
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(2, blocked.get(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failuresReleaseTheirChunks() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var scheduler = new ChunkRegionScheduler(pool);
            var thrown = scheduler.<Integer>submit(0, 0, 1, () -> {
                throw new IllegalStateException("boom");
            });
            var failed = scheduler.<Integer>submit(0, 0, 1,
                () -> CompletableFuture.failedFuture(new IllegalStateException("late")));
            var after = scheduler.submit(0, 0, 1, () -> CompletableFuture.completedFuture(5));
            assertEquals(5, after.get(5, TimeUnit.SECONDS));
            // A job's chunks are released just before its future completes, so wait for the failures.
            assertThrows(ExecutionException.class, () -> thrown.get(5, TimeUnit.SECONDS));
            assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
            assertEquals(0, scheduler.running());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long key(int x, int z) {
        return (long) x << 32 | (z & 0xFFFFFFFFL);
    }
}
