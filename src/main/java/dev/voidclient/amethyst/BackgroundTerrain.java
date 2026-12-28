package dev.voidclient.amethyst;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.LoggerFactory;

/**
 * Schedules fast terrain shapes by default. Only saves that explicitly opt into full generation use
 * the integrated server's chunk tickets. That mode writes real chunks and throttles as tick time rises.
 */
final class BackgroundTerrain implements AutoCloseable {
    private volatile TerrainShapes shapes;
    private NearbyChunks nearby;
    private boolean checked;
    private boolean full;
    private boolean automatic;
    final TerrainUsage usage = new TerrainUsage();
    final Path shapeFolder;

    BackgroundTerrain(Path shapeFolder) {
        this.shapeFolder = shapeFolder;
    }

    TerrainShapes shapes() {
        return shapes;
    }

    String fullStatus() {
        return status.equals("running") ? "Generating" : status;
    }

    int ring() {
        return Math.min(ring, statusFar);
    }

    void preGenerate(Minecraft minecraft) {
        var current = shapes;
        if (current == null || minecraft.player == null) return;
        var center = minecraft.player.chunkPosition();
        var state = current.progress();
        boolean pin = state == null || !state.pinned();
        current.start(center.x(), center.z(), GraphicsProfiles.horizonDistance(), pin || automatic, pin);
    }

    @Override
    public void close() {
        var current = shapes;
        shapes = null;
        if (current != null) current.close();
        if (nearby != null) nearby.close();
        nearby = null;
    }

    private static final long BUSY_INTERVAL_NANOS = 100_000_000L;
    private static final long IDLE_INTERVAL_NANOS = 0L;
    /** Below this average tick time the server has spare time. */
    private static final long IDLE_TICK_NANOS = 15_000_000L;
    /** Above this average tick time no new chunks are requested. A tick is 50 ms. */
    private static final long BUSY_TICK_NANOS = 30_000_000L;
    /**
     * Requests at once while the server is idle. Most finish within a tick, so this many each game tick, up to
     * 20 times a second, is what bounds the speed: a few per core, leaving the render and server threads theirs.
     */
    private static final int MAX_IN_FLIGHT = Math.clamp(2L * (Runtime.getRuntime().availableProcessors() - 2), 4, 48);
    private static final int BUSY_IN_FLIGHT = 2;
    /**
     * New requests per game tick. This runs 20 times a second, so it caps generation at 20 times this many chunks a
     * second; at 8 it was 160, which takes minutes to cross a thousand blocks.
     */
    private static final int MAX_STARTS_PER_TICK = 48;
    /** Chunks generated in this game session, for the debug screen. */
    private static final AtomicInteger GENERATED = new AtomicInteger();
    /** Checking a known chunk is cheap, so one tick can skip many of them to reach new terrain. */
    private static final int MAX_CHECKS_PER_TICK = 8192;
    /** Chunks that could not be sampled in this session, so a new scan does not request them again. */
    private final Set<Long> failed = ConcurrentHashMap.newKeySet();
    private long nextRequest;
    private int centerX = Integer.MIN_VALUE;
    private int centerZ = Integer.MIN_VALUE;
    private int ring;
    private int step;
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
    /** What generation is doing now, for the debug screen. */
    private volatile String status = "";
    private volatile int statusRing;
    private volatile int statusFar;
    private volatile int statusInFlight;

    static int generated() {
        return GENERATED.get();
    }

    /** One line for the debug screen: how far generation has reached and what it waits for, if anything. */
    String debugLine() {
        var current = shapes;
        var p = current == null ? null : current.progress();
        if (p != null) {
            return "Generating: " + p.ready() + "/" + p.total() + " shape tiles (" + p.radius()
                + " chunks, " + p.state() + "), "
                + NearbyChunks.made() + " real chunks";
        }
        if (status.equals("shape sampling unavailable")) return "Generating: " + status;
        if (status.isEmpty()) {
            return null;
        }
        return String.format(Locale.ROOT, "Generating: ring %d/%d chunks, %d in flight, %d made%s",
            statusRing, statusFar, statusInFlight, GENERATED.get(), status.equals("running") ? "" : " (" + status + ")");
    }

    private void report(String state, int far) {
        status = state;
        statusRing = ring;
        statusFar = far;
        statusInFlight = inFlight.size();
    }

    /** How many requests may run at once, and how far apart they start, for an average server tick time. */
    static long interval(long averageTickNanos) {
        if (averageTickNanos > BUSY_TICK_NANOS) {
            return -1L;
        }
        return averageTickNanos < IDLE_TICK_NANOS ? IDLE_INTERVAL_NANOS : BUSY_INTERVAL_NANOS;
    }

    /**
     * Fewer requests at once when the game itself runs slowly, so generation never makes it stutter. A frame rate
     * held down on purpose, by the frame limit, VSync or the game's own idle limit, does not count as slow.
     */
    static int throttle(int requests, int fps, int limit) {
        if (fps >= 0.85 * Math.min(limit, 260)) {
            return requests;
        }
        if (fps < 50) {
            return 1;
        }
        return fps < 100 ? Math.max(1, requests / 2) : requests;
    }

    /** Whether a frame limit or VSync leaves the processor time to spare. */
    private static boolean capped(Minecraft minecraft) {
        int limit = minecraft.getFramerateLimitTracker().getFramerateLimit();
        return limit < 260 && minecraft.getFps() >= 0.95 * limit;
    }

    static int maxInFlight(long averageTickNanos) {
        return averageTickNanos < IDLE_TICK_NANOS ? MAX_IN_FLIGHT : BUSY_IN_FLIGHT;
    }

    void tick(Minecraft minecraft, VoxelIngest voxels, SavedTerrainImport saved, String world, int far) {
        var server = minecraft.getSingleplayerServer();
        var player = minecraft.player;
        if (server == null || player == null) {
            report("", far);
            return;
        }
        boolean menu = minecraft.gui.screen() != null;
        boolean enabled = GraphicsProfiles.backgroundGeneration(world);
        boolean useFull = GraphicsProfiles.fullGeneration(world);
        if (useFull != full) {
            close();
            full = useFull;
            checked = false;
            ring = 0;
        }
        if (!full) {
            if (!checked) {
                var level = server.getLevel(minecraft.level.dimension());
                if (level == null) return;
                checked = true;
                try {
                    shapes = TerrainShapes.create(level, shapeFolder);
                } catch (RuntimeException error) {
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Cannot sample this terrain generator", error);
                }
            }
            if (shapes != null) {
                var center = player.chunkPosition();
                if (automatic && !enabled) shapes.start(center.x(), center.z(), far, false, false);
                automatic = enabled;
                int budget = server.getAverageTickTimeNanos() > BUSY_TICK_NANOS ? 1 :
                    throttle(8, minecraft.getFps(), minecraft.getFramerateLimitTracker().getFramerateLimit());
                shapes.update(center.x(), center.z(), far, enabled, menu, budget);
                if (nearby == null && enabled) {
                    nearby = new NearbyChunks(server.getLevel(minecraft.level.dimension()), voxels, saved);
                }
                if (nearby != null) {
                    // The whole view comes first, then the detail close by.
                    var progress = shapes.progress();
                    boolean ready = enabled && budget > 1 && progress != null && progress.finished();
                    nearby.update(center.x(), center.z(), Math.min(far, NearbyChunks.radius(GraphicsProfiles.surfaceDetail())),
                        !ready ? 0 : menu ? 1 : budget == 8 && capped(minecraft) ? 10 : budget);
                }
            } else {
                report("shape sampling unavailable", far);
            }
            return;
        }
        if (!enabled) {
            report("off for this world", far);
            return;
        }
        if (voxels.busy()) {
            report("converting " + voxels.queued() + " chunks", far);
            return;
        }
        long now = System.nanoTime();
        long tickTime = server.getAverageTickTimeNanos();
        long interval = interval(tickTime);
        if (interval < 0) {
            report("server busy", far);
            return;
        }
        report(ring > far ? "done" : menu ? "low priority" : "running", far);
        if (now < nextRequest || inFlight.size() >= maxInFlight(tickTime)) {
            return;
        }
        int near = minecraft.options.getEffectiveRenderDistance() + 1;
        var center = player.chunkPosition();
        // Far rings barely change after a short move, so let a long scan make progress.
        int slack = Math.max(2, ring / 8);
        if (ring == 0 || Math.abs((long) center.x() - centerX) > slack
                || Math.abs((long) center.z() - centerZ) > slack || ring < near) {
            centerX = center.x();
            centerZ = center.z();
            ring = near;
            step = 0;
        }
        var batch = new ArrayList<ChunkPos>();
        int limit = Math.min(MAX_STARTS_PER_TICK, throttle(maxInFlight(tickTime), minecraft.getFps(),
            minecraft.getFramerateLimitTracker().getFramerateLimit()) - inFlight.size());
        if (menu) {
            limit = Math.min(limit, Math.max(0, 1 - inFlight.size()));
            interval = Math.max(interval, BUSY_INTERVAL_NANOS);
        }
        for (int checks = 0; checks < MAX_CHECKS_PER_TICK && ring <= far && batch.size() < limit; checks++) {
            var candidate = nextChunk();
            long key = candidate.pack();
            if (voxels.store.hasChunk(candidate.x(), candidate.z()) || failed.contains(key) || !inFlight.add(key)) {
                continue;
            }
            batch.add(candidate);
        }
        if (batch.isEmpty()) {
            return;
        }
        nextRequest = now + interval;
        var dimension = minecraft.level.dimension();
        server.executeIfPossible(() -> {
            var level = server.getLevel(dimension);
            for (var candidate : batch) {
                var request = new CompletableFuture<Void>();
                request.whenComplete((ignored, error) -> inFlight.remove(candidate.pack()));
                if (level == null || server.getAverageTickTimeNanos() > BUSY_TICK_NANOS) {
                    request.complete(null);
                } else {
                    load(server, level, voxels, candidate, request);
                }
            }
        });
    }

    /**
     * Runs on the server thread. Asking for the chunk here would block the server until it is ready, so that
     * part happens on another thread. The ticket lasts until the chunk can be saved, which keeps it from
     * being cancelled while it generates.
     */
    private void load(MinecraftServer server, ServerLevel level, VoxelIngest voxels, ChunkPos position,
            CompletableFuture<Void> request) {
        try {
            var source = level.getChunkSource();
            source.addTicket(new Ticket(TicketType.PLAYER_SPAWN, ChunkLevel.byStatus(ChunkStatus.FEATURES)), position);
            CompletableFuture.supplyAsync(() -> source.getChunkFuture(position.x(), position.z(),
                    ChunkStatus.FEATURES, true), Util.backgroundExecutor())
                .thenCompose(future -> future)
                .whenCompleteAsync((result, error) -> {
                    try {
                        if (error != null) {
                            LoggerFactory.getLogger("Amethyst Renderer")
                                .warn("Distant generation failed at {}", position, error);
                            failed.add(position.pack());
                        } else if (result.orElse(null) instanceof ChunkAccess chunk) {
                            // Finished chunks come back in a wrapper.
                            voxels.submit(chunk instanceof ImposterProtoChunk wrapper ? wrapper.getWrapped() : chunk);
                            GENERATED.incrementAndGet();
                        } else {
                            failed.add(position.pack());
                        }
                    } finally {
                        request.complete(null);
                    }
                }, server);
        } catch (RuntimeException exception) {
            LoggerFactory.getLogger("Amethyst Renderer")
                .warn("Could not request distant chunk {}", position, exception);
            failed.add(position.pack());
            request.complete(null);
        }
    }

    private ChunkPos nextChunk() {
        int edge = 2 * ring;
        int side = step / edge;
        int along = step % edge;
        int x = switch (side) {
            case 0 -> -ring + along;
            case 1 -> ring;
            case 2 -> ring - along;
            default -> -ring;
        };
        int z = switch (side) {
            case 0 -> -ring;
            case 1 -> -ring + along;
            case 2 -> ring;
            default -> ring - along;
        };
        if (++step == 8 * ring) {
            ring++;
            step = 0;
        }
        return new ChunkPos(centerX + x, centerZ + z);
    }
}
