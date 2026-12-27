package dev.voidclient.amethyst;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the chunks around a point on an operator's command, nearest first, and lets the game save them. Its place is
 * kept in the world's folder, so it goes on after a restart. Server thread only.
 */
final class ServerGeneration {
    private static final Logger LOG = LoggerFactory.getLogger("Amethyst Server");
    static final int MAX_RADIUS = 2048;
    /** Above this average tick time no chunks are requested, above the lower one only a few. A tick is 50 ms. */
    private static final long BUSY_TICK_NANOS = 35_000_000L;
    private static final long IDLE_TICK_NANOS = 20_000_000L;
    private static final int MAX_IN_FLIGHT = Math.clamp(4L * Runtime.getRuntime().availableProcessors(), 8, 64);
    private static final int BUSY_IN_FLIGHT = 2;
    /** Loaded chunks that may wait to be saved, so a slow disk cannot fill the memory. */
    private static final int MAX_LOADED = (int) Math.clamp(Runtime.getRuntime().maxMemory() >> 18, 1500L, 16_000L);
    private static final int MAX_CHECKS = 8192;
    private static final long MIN_FREE_BYTES = 2L << 30;
    /** The last chunks are unloaded and saved within this many ticks. */
    private static final int SETTLE_TICKS = 100;
    private static final int SAVE_TICKS = 200;
    private static final int REPORT_TICKS = 1200;

    /** What the file holds. {@code next} counts places, {@code done} those of them within the radius. */
    static final class State {
        String dimension;
        int x;
        int z;
        int radius;
        long next;
        long done;
        boolean paused;

        boolean valid() {
            return dimension != null && Identifier.tryParse(dimension) != null && radius >= 1 && radius <= MAX_RADIUS
                && next >= 0 && done >= 0;
        }
    }

    final ServerLevel level;
    final State state;
    final long total;
    private final Path file;
    /** The places being made, in the order they were started, with the number done before each. */
    private final LinkedHashMap<Long, Long> inFlight = new LinkedHashMap<>();
    private final int loadedBefore;
    private boolean closed;
    private boolean filling;
    private int ticks;
    private int settled;
    private int failed;
    private String waiting = "";
    private long measured = System.nanoTime();
    private long measuredDone;
    private double perSecond;

    ServerGeneration(ServerLevel level, State state, Path file) {
        this.level = level;
        this.state = state;
        this.file = file;
        total = count(state.radius);
        loadedBefore = level.getChunkSource().getLoadedChunksCount();
        measuredDone = done();
    }

    /** The job a world was left with, or null. */
    static ServerGeneration load(MinecraftServer server, Path file) {
        if (!Files.isRegularFile(file)) return null;
        try {
            var state = new Gson().fromJson(Files.readString(file), State.class);
            if (state != null && state.valid()) {
                var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.tryParse(state.dimension)));
                if (level != null) return new ServerGeneration(level, state, file);
            }
            LOG.warn("Cannot go on with the generation in {}", file);
        } catch (IOException | RuntimeException exception) {
            LOG.warn("Could not read {}", file, exception);
        }
        return null;
    }

    /**
     * The place with this number: squares the size of a region file on a spiral around the one at 0, 0, and the rows
     * of each to and fro. A chunk needs others up to eleven away in part. Going around in rings of single chunks
     * would load those again for every ring, and keep several times as many in memory.
     */
    static ChunkPos place(long number) {
        var square = square(number >> 10);
        int row = (int) (number & 1023) >> 5;
        int column = (int) number & 31;
        return new ChunkPos(square.x() * 32 + ((row & 1) == 0 ? column : 31 - column), square.z() * 32 + row);
    }

    private static ChunkPos square(long number) {
        if (number == 0) return new ChunkPos(0, 0);
        int ring = (int) ((Math.sqrt(number) + 1) / 2);
        long inside = (2L * ring - 1) * (2L * ring - 1);
        int step = (int) (number - inside);
        int along = step % (2 * ring);
        return switch (step / (2 * ring)) {
            case 0 -> new ChunkPos(-ring + along, -ring);
            case 1 -> new ChunkPos(ring, -ring + along);
            case 2 -> new ChunkPos(ring - along, ring);
            default -> new ChunkPos(-ring, ring - along);
        };
    }

    /** The first number past all places that can be within a radius of a chunk in the square at 0, 0. */
    static long end(int radius) {
        long side = 2L * ((radius + 31) / 32) + 1;
        return side * side << 10;
    }

    /** How many chunks lie within a radius. */
    static long count(int radius) {
        long count = 0;
        for (long x = -radius; x <= radius; x++) {
            count += 2 * (long) Math.sqrt((long) radius * radius - x * x) + 1;
        }
        return count;
    }

    long done() {
        return state.done - inFlight.size();
    }

    boolean started() {
        return !state.paused;
    }

    /** Whether every chunk was made and has had time to be saved. */
    boolean settled() {
        return settled >= SETTLE_TICKS;
    }

    int failed() {
        return failed;
    }

    void pause(boolean pause) {
        state.paused = pause;
        waiting = "";
        restartMeasuring();
        save();
    }

    private void restartMeasuring() {
        measured = System.nanoTime();
        measuredDone = done();
        perSecond = 0;
    }

    void tick() {
        if (state.paused || closed) return;
        ticks++;
        if (ticks % SAVE_TICKS == 0) {
            long now = System.nanoTime();
            double speed = (done() - measuredDone) * 1e9 / (now - measured);
            perSecond = perSecond == 0 ? speed : 0.7 * perSecond + 0.3 * speed;
            measured = now;
            measuredDone = done();
            save();
        }
        if (ticks % REPORT_TICKS == 0 && !finished()) LOG.info(describe());
        if (ticks % SAVE_TICKS == 1 && !finished() && diskFull()) {
            pause(true);
            ServerCommand.announce(level.getServer(), "Pre-generation paused: less than 2 GB is free on the disk. "
                + "Free some space, then run /amethyst pregen continue");
            return;
        }
        if (finished()) {
            settled++;
        } else {
            fill();
        }
    }

    private boolean finished() {
        return state.next >= end(state.radius) && inFlight.isEmpty();
    }

    private boolean diskFull() {
        try {
            return Files.getFileStore(file.getParent()).getUsableSpace() < MIN_FREE_BYTES;
        } catch (IOException exception) {
            return false;
        }
    }

    private int allowed() {
        long tick = level.getServer().getAverageTickTimeNanos();
        if (tick > BUSY_TICK_NANOS) {
            waiting = "waiting while the server is busy";
            return 0;
        }
        // Players flying about load chunks of their own.
        int others = loadedBefore + level.players().size() * 1500;
        if (level.getChunkSource().getLoadedChunksCount() > others + MAX_LOADED) {
            waiting = "waiting for chunks to be saved";
            return 0;
        }
        waiting = "";
        return tick < IDLE_TICK_NANOS ? MAX_IN_FLIGHT : BUSY_IN_FLIGHT;
    }

    /** Starts chunks up to what the server can take now. */
    private void fill() {
        // A chunk that is there already may be done before its request returns.
        if (filling || closed || state.paused) return;
        filling = true;
        try {
            int allowed = allowed();
            long end = end(state.radius);
            long reach = (long) state.radius * state.radius;
            for (int checks = 0; checks < MAX_CHECKS && inFlight.size() < allowed && state.next < end; checks++) {
                long number = state.next++;
                var place = place(number);
                var position = new ChunkPos((state.x & ~31) + place.x(), (state.z & ~31) + place.z());
                long dx = position.x() - state.x;
                long dz = position.z() - state.z;
                if (dx * dx + dz * dz > reach) continue;
                long before = state.done++;
                if (level.getWorldBorder().isWithinBounds(position)) {
                    inFlight.put(number, before);
                    make(number, position);
                }
            }
        } finally {
            filling = false;
        }
    }

    /**
     * Asking for the chunk here would block the server until it is ready, so that part happens on another thread. The
     * ticket runs out by itself once the chunk is made.
     */
    private void make(long number, ChunkPos position) {
        var source = level.getChunkSource();
        source.addTicket(new Ticket(TicketType.PLAYER_SPAWN, ChunkLevel.byStatus(ChunkStatus.FULL)), position);
        CompletableFuture.supplyAsync(() -> source.getChunkFuture(position.x(), position.z(), ChunkStatus.FULL, true),
                Util.backgroundExecutor())
            .thenCompose(future -> future)
            .whenCompleteAsync((result, error) -> {
                if (closed) return;
                inFlight.remove(number);
                if (error != null || result.orElse(null) == null) {
                    if (failed++ == 0) LOG.warn("Could not generate chunk {}", position, error);
                }
                fill();
            }, level.getServer());
    }

    /** One line on how far it is. */
    String describe() {
        var text = new StringBuilder(String.format(Locale.ROOT, "Pre-generation in %s: %,d of %,d chunks (%d%%)",
            state.dimension, done(), total, 100 * done() / total));
        if (state.paused) return text.append(", paused").toString();
        if (!waiting.isEmpty()) text.append(", ").append(waiting);
        if (perSecond >= 1) {
            text.append(String.format(Locale.ROOT, ", %.0f a second, about %s left", perSecond,
                time((long) ((total - done()) / perSecond))));
        }
        return text.toString();
    }

    static String time(long seconds) {
        if (seconds < 60) return seconds + " s";
        long minutes = (seconds + 30) / 60;
        return minutes < 60 ? minutes + " min" : minutes / 60 + " h " + minutes % 60 + " min";
    }

    /** What to go on with: chunks still being made count as not started. */
    State saved() {
        var saved = new State();
        saved.dimension = state.dimension;
        saved.x = state.x;
        saved.z = state.z;
        saved.radius = state.radius;
        saved.paused = state.paused;
        var first = inFlight.isEmpty() ? null : inFlight.firstEntry();
        saved.next = first == null ? state.next : first.getKey();
        saved.done = first == null ? state.done : first.getValue();
        return saved;
    }

    void save() {
        try {
            Files.createDirectories(file.getParent());
            var pending = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(pending, new Gson().toJson(saved()));
            Files.move(pending, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) {
            LOG.warn("Could not write {}", file, exception);
        }
    }

    /** Ends it. A finished job leaves no file, so it does not start again. */
    void close(boolean keep) {
        if (keep) save();
        closed = true;
        if (keep) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException exception) {
            LOG.warn("Could not delete {}", file, exception);
        }
    }
}
