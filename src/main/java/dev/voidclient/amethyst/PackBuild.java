package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import net.minecraft.resources.Identifier;

/** Serial preparation on a worker. Device calls and pipeline finalization stay on the render thread. */
final class PackBuild implements AutoCloseable {
    private static final ExecutorService TRANSLATORS = Executors
        .newFixedThreadPool(Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 3),
            Thread.ofPlatform().daemon().name("Amethyst shader translation ", 0)
                .priority(Thread.NORM_PRIORITY - 1).factory());
    private final ConcurrentLinkedQueue<Runnable> uploads = new ConcurrentLinkedQueue<>();
    private final List<CompiledRenderPipeline> owned = new ArrayList<>();
    private volatile boolean finished;
    private volatile boolean closing;
    private boolean completed;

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

    /** At most one expensive device operation per frame, even when building a large pack. */
    boolean advance() {
        var next = uploads.poll();
        if (next != null) next.run();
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
        return submit(() -> {
            checkOpen(); // The user can switch again between queuing the work and the next frame.
            return command.get();
        });
    }

    private <T> T submit(Supplier<T> command) {
        return CompletableFuture.supplyAsync(command, uploads::add).join();
    }

    void upload(Runnable command) {
        gpu(() -> { command.run(); return null; });
    }

    // Pack translation has expanded all includes. Minecraft's built-in programs still use its own cache.
    private static final ShaderSource SOURCE = new ShaderSource() {
        public String getShader(Identifier id, ShaderType type) { return ShaderPacks.shader(id, type); }
        public CachedIncludeSource getInclude(Identifier id) { return null; }
        public void close() {}
    };

    /** Compiles a pipeline for passes with these attachments; {@code depth} is null without a depth buffer. */
    CompiledRenderPipeline compile(RenderPipeline pipeline, GpuFormat depth, GpuFormat... colors) {
        var future = gpu(() -> GamePipelines.compile(pipeline, SOURCE, depth, colors));
        var pending = future.join(); // Only the loader waits for the compiler.
        // A pending pipeline must be finalized even if a world is being unloaded.
        return submit(() -> {
            var compiled = pending.finishCompile();
            if (compiled != null) owned.add(compiled);
            return compiled;
        });
    }

    @Override public void close() {
        closing = true;
        // Only level teardown needs to drain an unfinished job. Pack changes never wait.
        while (!advance()) LockSupport.parkNanos(100_000L);
        for (var pipeline : owned) pipeline.close();
        owned.clear();
    }
}
