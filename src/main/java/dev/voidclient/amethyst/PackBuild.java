package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/** Serial preparation on a worker. Device calls and pipeline finalization stay on the render thread. */
final class PackBuild implements AutoCloseable {
    private static final ExecutorService TRANSLATORS = Executors
        .newFixedThreadPool(Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 3),
            Thread.ofPlatform().daemon().name("Amethyst shader translation ", 0)
                .priority(Thread.NORM_PRIORITY - 1).factory());
    // Uploads/compute/registry work may be expensive and are never opportunistically dispatched.
    private record Work(int kind, Runnable task) {}
    private static final int GENERAL = 0, PIPELINE_START = 1, PIPELINE_FINISH = 2;
    private final LinkedBlockingQueue<Work> uploads = new LinkedBlockingQueue<>();
    // Access only on the owning render thread; preserves FIFO if idle sees work it cannot start.
    private Work deferred;
    private final long[] worst = new long[3];
    private long maxIdleOp, idleBeyondDeadline;
    private final List<CompiledRenderPipeline> owned = new ArrayList<>();
    private volatile boolean finished;
    private volatile boolean closing;
    private boolean completed;

    private final boolean profile = Boolean.getBoolean("amethyst.loadProfile");
    private long waitNs, runNs, futureNs, sourceNs;
    private long lastFrame, maxGap, maxOp;
    private final java.util.ArrayList<Long> frameGaps = new java.util.ArrayList<>();
    private int operations, idleOps, pipelines;
    private static final boolean IDLE_LOAD = !"false".equalsIgnoreCase(System.getProperty("amethyst.idlePackWork", "true"));

    void sourceTime(long ns) { sourceNs = ns; }
    void report(String name) {
        if (!profile) return;
        frameGaps.sort(Long::compare);
        long p95 = frameGaps.isEmpty() ? 0 : frameGaps.get((int)((frameGaps.size()-1)*.95));
        long p99 = frameGaps.isEmpty() ? 0 : frameGaps.get((int)((frameGaps.size()-1)*.99));
        org.slf4j.LoggerFactory.getLogger("Amethyst Renderer").info("LoadProfile pack={} pipelines={} ops={} idle={} queue_ms={} device_ms={} waitCompiler_ms={} loadSource_ms={} frames={} p95_us={} p99_us={} maxFrame_us={} maxOp_us={} maxIdleOp_us={} maxIdleOverrun_us={}",
            name, pipelines, operations, idleOps, waitNs/1000000, runNs/1000000, futureNs/1000000, sourceNs/1000000,
            frameGaps.size(), p95/1000, p99/1000, maxGap/1000, maxOp/1000, maxIdleOp/1000, idleBeyondDeadline/1000);
    }

    /** Only consume a frame limiter's real idle time. Never spin or wait on shader compilation. */
    void idle(long frameDeadline) {
        if (!IDLE_LOAD || closing || finished || Thread.currentThread().isInterrupted()) return;
        if (deferred != null && deferred.kind == GENERAL) return;
        long now = System.nanoTime();
        long remaining = frameDeadline - now - 1_500_000L;
        if (remaining < 600_000L) return;
        long stop = now + Math.min(7_000_000L, remaining);
        for (int i = 0; i < 16 && !finished && !closing; i++) {
            long left = stop - System.nanoTime();
            if (left < 250_000L) break;
            Work work = deferred;
            if (work == null) {
                try { work = uploads.poll(left - 100_000L, TimeUnit.NANOSECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            if (work == null) break;
            long begin = System.nanoTime();
            // The very first submit/finish can be slow on an unfamiliar device. Measure it on
            // the normal path first and admit later commands only if the observed cost fits.
            if (work.kind == GENERAL || worst[work.kind] == 0 || worst[work.kind] > 2_500_000L
                    || stop - begin < worst[work.kind] + 350_000L) {
                deferred = work; break;
            }
            deferred = null;
            execute(work);
            if (profile) {
                long end = System.nanoTime();
                idleOps++; maxIdleOp = Math.max(maxIdleOp, end - begin);
                idleBeyondDeadline = Math.max(idleBeyondDeadline, end - frameDeadline);
            }
        }
    }

    void start(Runnable task) {
        Thread.ofPlatform().daemon().name("Amethyst shader loader").priority(Thread.NORM_PRIORITY - 1).start(() -> {
            try {
                task.run();
                completed = true;
            } finally {
                finished = true;
            }
        });
    }

    private void execute(Work work) {
        if (work.kind == GENERAL || !IDLE_LOAD) { work.task.run(); return; }
        long begin = System.nanoTime();
        try { work.task.run(); }
        finally { worst[work.kind] = Math.max(worst[work.kind], System.nanoTime() - begin); }
    }

    /** At most one general/unknown-cost device operation per rendered frame. */
    boolean advance() {
        if (profile) {
            long now = System.nanoTime();
            if (lastFrame != 0 && !closing) {
                long d = now - lastFrame; maxGap = Math.max(maxGap, d);
                if (frameGaps.size() < 20000) frameGaps.add(d);
            }
            lastFrame = now;
        }
        var next = deferred;
        deferred = null;
        if (next == null) next = uploads.poll();
        if (next != null) execute(next);
        return finished;
    }

    // A loader that unwound through an Error also reaches the finally block. Never publish its partial state.
    boolean completed() {
        return finished && completed && !closing;
    }

    // Independent fullscreen programs can be translated while earlier GPU pipelines compile.
    CompletableFuture<PackTranslator.Program> translate(ShaderPack.Stage stage, String defines,
            PackTranslator.Mode mode, List<PackTranslator.Custom> customs) {
        var storage = PackTranslator.STORAGE.get();
        return CompletableFuture.supplyAsync(() -> {
            checkOpen();
            PackTranslator.STORAGE.set(storage);
            try {
                return PackTranslator.translate(stage.vertex(), stage.fragment(), defines, mode, customs, stage.version());
            } finally {
                PackTranslator.STORAGE.remove();
            }
        }, TRANSLATORS);
    }

    void cancel() {
        closing = true;
    }

    void checkOpen() {
        if (closing) throw new CancellationException();
    }

    /**
     * A superseded pack is not an unsupported shader. Stage-specific fallback catches call
     * this before logging or trying another path, allowing the outer loader to unwind once.
     * Real translation/driver failures on an active request still follow the old fallback.
     */
    void propagateCancellation(RuntimeException failure) {
        checkOpen();
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof CancellationException cancelled) throw cancelled;
    }


    <T> T gpu(Supplier<T> command) {
        checkOpen();
        return submit(GENERAL, () -> {
            checkOpen(); // The user can switch again between queuing the work and the next frame.
            return command.get();
        });
    }

    private <T> T submit(int kind, Supplier<T> command) {
        java.util.concurrent.Executor enqueue = action -> uploads.add(new Work(kind, action));
        if (!profile) return CompletableFuture.supplyAsync(command, enqueue).join();
        long queued = System.nanoTime();
        return CompletableFuture.supplyAsync(() -> {
            long entered = System.nanoTime();
            waitNs += entered - queued; operations++;
            try { return command.get(); }
            finally {
                long duration = System.nanoTime() - entered; runNs += duration; maxOp = Math.max(maxOp, duration);
            }
        }, enqueue).join();
    }

    void upload(Runnable command) {
        gpu(() -> { command.run(); return null; });
    }

    // Pack translation has expanded all includes. Minecraft's built-in programs still use its own cache.
    private static final ShaderSource SOURCE = GamePipelines.source(ShaderPacks::shader);

    static boolean isPackSource(Object source) { return source == SOURCE; }

    /** Compiles a pipeline for passes with these attachments; {@code depth} is null without a depth buffer. */
    CompiledRenderPipeline compile(RenderPipeline pipeline, GpuFormat depth, GpuFormat... colors) {
        checkOpen();
        var future = submit(PIPELINE_START, () -> {
            checkOpen();
            return GamePipelines.compile(pipeline, SOURCE, depth, colors);
        });
        long waiting = profile ? System.nanoTime() : 0;
        var pending = future.join();
        if (profile) { futureNs += System.nanoTime() - waiting; pipelines++; } // Only the loader waits for the compiler.
        // A pending pipeline must be finalized even if a world is being unloaded.
        return submit(PIPELINE_FINISH, () -> {
            var compiled = GamePipelines.finish(pending);
            if (compiled != null) owned.add(compiled);
            return compiled;
        });
    }

    @Override public void close() {
        closing = true;
        // Only level teardown needs to drain an unfinished job. Pack changes never wait.
        while (!advance()) LockSupport.parkNanos(100_000L);
        owned.forEach(GamePipelines::close);
        owned.clear();
    }
}
