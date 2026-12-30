package dev.voidclient.amethyst;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PackFrameWorkTest {
    @Test void generalUploadsNeverRunInIdleAndRemainFifoOnTheRenderThread() {
        assertTimeoutPreemptively(Duration.ofSeconds(4), () -> {
            var job = new PackBuild();
            var sent = new CountDownLatch(1);
            var order = new AtomicInteger();
            var thread = new AtomicReference<Thread>();
            job.start(() -> {
                sent.countDown();
                job.upload(() -> { thread.set(Thread.currentThread()); order.compareAndSet(0, 1); });
                job.upload(() -> { order.compareAndSet(1, 2); });
            });
            assertTrue(sent.await(1, TimeUnit.SECONDS));
            for (int i = 0; i < 10; i++) job.idle(System.nanoTime() + 16_000_000L);
            assertEquals(0, order.get());
            while (!job.advance()) Thread.sleep(1);
            assertSame(Thread.currentThread(), thread.get());
            assertEquals(2, order.get());
            assertTrue(job.completed());
            job.close();
        });
    }
}
