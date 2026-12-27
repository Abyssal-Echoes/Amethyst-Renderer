package dev.voidclient.amethyst;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The server's side of distant terrain. It keeps the saved chunks around players as voxel tiles, in the world's
 * folder, and sends clients that ask the ones they lack. Chunks come from the region files alone, by the time each
 * was last saved, so nothing is loaded into the world and edits follow once the game has saved them.
 */
public final class ServerTerrain {
    private static final Logger LOG = LoggerFactory.getLogger("Amethyst Server");
    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final long BUSY_TICK_NANOS = 35_000_000L;
    private static final long RESCAN_NANOS = 180_000_000_000L;
    private static final int RESCAN_DISTANCE = 16;
    private static final int MAX_READING = 16;
    private static final int MAX_CONVERTED = 256;
    private static final int MAX_QUEUED_WANTS = 2048;
    private static final int MAX_PREPARING = 16;
    private static final int MAX_INBOX = 4096;

    private static volatile ServerTerrain active;

    /** Settings in {@code config/amethyst-server.json}. */
    static final class Config {
        boolean enabled = true;
        /** How far terrain is sent around each player, in chunks. */
        int radiusChunks = 256;
        /** The most sent to one player, in kilobytes a second. */
        int kilobytesPerSecond = 1024;
        /** The most sent to all players together, in kilobytes a second. */
        int totalKilobytesPerSecond = 8192;
        /** Dimensions to send, such as "minecraft:overworld". Empty means all. */
        List<String> dimensions = new ArrayList<>();

        Config checked() {
            radiusChunks = Math.clamp(radiusChunks, 16, 2048);
            kilobytesPerSecond = Math.clamp(kilobytesPerSecond, 16, 1 << 20);
            totalKilobytesPerSecond = Math.clamp(totalKilobytesPerSecond, 16, 1 << 20);
            if (dimensions == null) dimensions = new ArrayList<>();
            return this;
        }

        static Config load(Path file) {
            Gson gson = new GsonBuilder().setPrettyPrinting().create();
            var config = new Config();
            try {
                if (Files.isRegularFile(file)) {
                    var read = gson.fromJson(Files.readString(file), Config.class);
                    return read == null ? config : read.checked();
                }
                Files.createDirectories(file.getParent());
                Files.writeString(file, gson.toJson(config) + "\n");
            } catch (IOException | RuntimeException exception) {
                LOG.warn("Could not read {}; using the defaults", file, exception);
            }
            return config;
        }
    }

    private record Message(UUID player, byte[] data) {}

    /** What a region file holds: a chunk and when it was last saved. */
    record Saved(int x, int z, int time) {}

    private final MinecraftServer server;
    private final Config config;
    private final int blocks = TerrainWire.blocks();
    private final ConcurrentLinkedQueue<Message> inbox = new ConcurrentLinkedQueue<>();
    private final AtomicInteger waiting = new AtomicInteger();
    private final Map<ServerLevel, Area> areas = new HashMap<>();
    private final Map<UUID, Viewer> viewers = new HashMap<>();
    private final ExecutorService readers = workers("Amethyst server terrain reader", 2);
    private final ExecutorService packers = workers("Amethyst server terrain packer", 2);
    private volatile boolean closed;
    private int sessions;
    /** Bytes that may be sent to all players now. */
    private double shared;
    private int turn;
    private ServerGeneration generation;
    /** Reads what the generation made, so it is ready before a player asks. */
    private Search generated;
    private boolean lastSearch;

    private static ExecutorService workers(String name, int count) {
        return Executors.newFixedThreadPool(count, runnable -> Thread.ofPlatform().name(name).daemon(true)
            .priority(Thread.MIN_PRIORITY).unstarted(runnable));
    }

    private ServerTerrain(MinecraftServer server) {
        this.server = server;
        this.config = Config.load(FabricLoader.getInstance().getConfigDir().resolve("amethyst-server.json"));
        if (server.isDedicatedServer()) generation = ServerGeneration.load(server, generationFile(server));
        if (generation != null) LOG.info(generation.describe());
    }

    private static Path generationFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("amethyst-terrain").resolve("pregeneration.json");
    }

    /** The terrain of a running server, or null once it has stopped. */
    static ServerTerrain of(MinecraftServer server) {
        synchronized (ServerTerrain.class) {
            if (server.isStopped()) return null;
            if (active == null || active.server != server) {
                if (active != null) active.close();
                active = new ServerTerrain(server);
            }
            return active;
        }
    }

    /** Takes a client's message, on any thread. */
    public static void receive(ServerPlayer player, byte[] data) {
        var server = player.level().getServer();
        if (!server.isDedicatedServer() && server.isSingleplayerOwner(player.nameAndId())) {
            return;
        }
        var terrain = of(server);
        if (terrain == null) return;
        if (terrain.waiting.incrementAndGet() > MAX_INBOX) {
            terrain.waiting.decrementAndGet();
            return;
        }
        terrain.inbox.add(new Message(player.getUUID(), data));
    }

    /** Called every server tick. */
    public static void tick(MinecraftServer server) {
        var terrain = active;
        if (terrain != null && terrain.server == server) {
            terrain.tick();
        } else if (server.isDedicatedServer() && server.getTickCount() <= 1
                && Files.isRegularFile(generationFile(server))) {
            of(server);
        }
    }

    /** Whether the server must not pause for want of players. Chunks are only saved while it runs. */
    public static boolean generating(MinecraftServer server) {
        var terrain = active;
        return terrain != null && terrain.server == server && terrain.generation != null
            && terrain.generation.started();
    }

    public static void stop(MinecraftServer server) {
        synchronized (ServerTerrain.class) {
            if (active != null && active.server == server) {
                active.close();
                active = null;
            }
        }
    }

    private void close() {
        closed = true;
        if (generation != null) generation.close(true);
        areas.values().forEach(Area::close);
        try {
            // The game exits soon after; a write cut off now would leave the coarse views out of date.
            for (var area : areas.values()) area.store.awaitClosed(5000L);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        areas.clear();
        viewers.clear();
        readers.shutdownNow();
        packers.shutdownNow();
    }

    ServerGeneration generation() {
        return generation;
    }

    /** Starts making chunks around a point, in place of a stopped job. A radius of 0 means the one that is sent. */
    ServerGeneration generate(ServerLevel level, int x, int z, int radius) {
        if (generation != null) generation.close(false);
        var state = new ServerGeneration.State();
        state.dimension = level.dimension().identifier().toString();
        state.x = x;
        state.z = z;
        state.radius = radius == 0 ? config.radiusChunks : radius;
        generation = new ServerGeneration(level, state, generationFile(server));
        generation.save();
        generated = null;
        lastSearch = false;
        return generation;
    }

    /** What an operator may not expect about a job, or null. */
    String note(ServerGeneration job) {
        if (!offered(job.state.dimension)) {
            return "Players are not sent distant terrain here, see config/amethyst-server.json";
        }
        return job.state.radius <= config.radiusChunks ? null : "Players are sent distant terrain up to "
            + config.radiusChunks + " chunks away, see radiusChunks in config/amethyst-server.json";
    }

    String describeGeneration() {
        if (!generation.settled()) return generation.describe();
        return "Pre-generation is done; reading " + (generated == null ? 0 : generated.imports.size())
            + " chunks for distant terrain";
    }

    private void tickGeneration(boolean busy) {
        var job = generation;
        job.tick();
        if (!job.started()) return;
        if (offered(job.state.dimension)) {
            if (generated == null) generated = new Search(areas.computeIfAbsent(job.level, Area::new));
            if (job.settled() && !lastSearch) {
                lastSearch = true;
                generated.again = true;
            }
            generated.find(job.state.x, job.state.z, job.state.radius);
            if (!busy) generated.area.read(generated.imports);
            if (!generated.done()) return;
        }
        if (!job.settled()) return;
        job.close(false);
        generation = null;
        generated = null;
        ServerCommand.announce(server, String.format(Locale.ROOT, "Pre-generation in %s is done: %,d chunks",
            job.state.dimension, job.total) + (job.failed() == 0 ? "" : ", " + job.failed() + " could not be made"));
    }

    private boolean offered(String dimension) {
        return config.enabled && (config.dimensions.isEmpty() || config.dimensions.contains(dimension));
    }

    private void tick() {
        for (Message message; (message = inbox.poll()) != null; ) {
            waiting.decrementAndGet();
            var player = server.getPlayerList().getPlayer(message.player);
            if (player == null) continue;
            try {
                handle(player, message.data);
            } catch (IOException | RuntimeException exception) {
                LOG.debug("Bad distant terrain message from {}", player.getUUID(), exception);
            }
        }
        viewers.entrySet().removeIf(entry -> {
            var player = server.getPlayerList().getPlayer(entry.getKey());
            return player == null || player.level() != entry.getValue().area.level;
        });
        boolean busy = server.getAverageTickTimeNanos() > BUSY_TICK_NANOS;
        if (generation != null) tickGeneration(busy);
        double rate = config.totalKilobytesPerSecond * 1024.0;
        shared = Math.min(rate, shared + rate / 20.0);
        // Another player goes first each tick, so one cannot use up what all share.
        var order = new ArrayList<>(viewers.entrySet());
        if (!order.isEmpty()) Collections.rotate(order, turn++ % order.size());
        for (var entry : order) {
            entry.getValue().tick(server.getPlayerList().getPlayer(entry.getKey()), busy);
        }
    }

    private void handle(ServerPlayer player, byte[] data) throws IOException {
        var in = TerrainWire.open(data);
        switch (in.readByte()) {
            case TerrainWire.HELLO -> {
                int protocol = in.readInt();
                int theirs = in.readInt();
                var level = player.level();
                var dimension = level.dimension().identifier().toString();
                byte status = protocol != TerrainWire.PROTOCOL ? TerrainWire.OTHER_VERSION
                    : theirs != blocks ? TerrainWire.OTHER_BLOCKS
                    : offered(dimension) ? TerrainWire.OFFERED : TerrainWire.NOT_HERE;
                int session = ++sessions;
                send(player, TerrainWire.offer(new TerrainWire.Offer(TerrainWire.PROTOCOL, status, session,
                    config.radiusChunks, level.getMinY(), level.getHeight(), dimension)));
                if (status == TerrainWire.OFFERED) {
                    var area = areas.computeIfAbsent(level, Area::new);
                    viewers.compute(player.getUUID(), (id, old) -> new Viewer(area, session,
                        old != null && old.area == area ? old : null));
                    LOG.info("Sending distant terrain of {} to {}", dimension, player.getPlainTextName());
                }
            }
            case TerrainWire.WANT -> {
                var viewer = viewers.get(player.getUUID());
                if (viewer == null || in.readInt() != viewer.session) return;
                for (var want : TerrainWire.readWants(in)) {
                    if (viewer.wants.size() < MAX_QUEUED_WANTS && inReach(player, want)) viewer.wants.add(want);
                }
            }
            default -> { }
        }
    }

    private boolean inReach(ServerPlayer player, TerrainWire.Want want) {
        double size = VoxelData.TILE << want.level();
        double dx = Math.max(0.0, Math.max(want.x() * size - player.getX(), player.getX() - (want.x() + 1) * size));
        double dz = Math.max(0.0, Math.max(want.z() * size - player.getZ(), player.getZ() - (want.z() + 1) * size));
        // Some room for a player who moved since asking.
        double reach = config.radiusChunks * 16.0 + 512.0;
        return dx * dx + dz * dz <= reach * reach;
    }

    private static void send(ServerPlayer player, byte[] data) {
        player.connection.send(new ClientboundCustomPayloadPacket(new TerrainPayload(data)));
    }

    /** One player who asked, and what is on its way to them. */
    private final class Viewer {
        final Area area;
        final int session;
        final ArrayDeque<TerrainWire.Want> wants = new ArrayDeque<>();
        final ConcurrentLinkedQueue<byte[]> ready = new ConcurrentLinkedQueue<>();
        final AtomicInteger preparing = new AtomicInteger();
        private double allowance;
        private int biomesSent;
        private final Search search;

        /** Goes on with the search of an earlier greeting, so greeting again and again costs nothing. */
        Viewer(Area area, int session, Viewer earlier) {
            this.area = area;
            this.session = session;
            search = earlier != null ? earlier.search : new Search(area);
        }

        void tick(ServerPlayer player, boolean busy) {
            search.find(player.chunkPosition().x(), player.chunkPosition().z(), config.radiusChunks);
            if (!busy) area.read(search.imports);
            double rate = config.kilobytesPerSecond * 1024.0;
            allowance = Math.min(rate, allowance + rate / 20.0);
            while (allowance > 0.0 && shared > 0.0) {
                var message = ready.poll();
                if (message == null) break;
                // Numbers of biomes are the server's own, so their names go ahead of the first tile using them.
                var names = area.store.biomes.from(biomesSent);
                if (!names.isEmpty()) {
                    send(player, TerrainWire.biomes(session, biomesSent, names));
                    biomesSent += names.size();
                }
                send(player, message);
                preparing.decrementAndGet();
                allowance -= message.length + 32;
                shared -= message.length + 32;
            }
            if (!area.store.opened()) return;
            boolean unfinished = !search.done();
            while (preparing.get() < MAX_PREPARING && !wants.isEmpty()) {
                var want = wants.poll();
                preparing.incrementAndGet();
                packers.execute(() -> ready.add(answer(want, unfinished)));
            }
        }

        private byte[] answer(TerrainWire.Want want, boolean unfinished) {
            byte kind = TerrainWire.NONE;
            int hash = 0;
            byte[] data = null;
            try {
                var stored = area.store.stored(want.level(), want.x(), want.z());
                if (stored != null) {
                    hash = TerrainWire.hash(stored);
                    kind = hash == want.hash() ? TerrainWire.SAME : TerrainWire.DATA;
                    if (kind == TerrainWire.DATA) data = TerrainWire.pack(VoxelData.decode(stored));
                }
            } catch (RuntimeException exception) {
                LOG.debug("Could not send tile {}", want, exception);
                kind = TerrainWire.NONE;
            }
            return TerrainWire.tile(new TerrainWire.Tile(session, want.level(), want.x(), want.z(), hash, kind,
                unfinished, data));
        }
    }

    /** Finds the saved chunks around a point that were not read yet. */
    private final class Search {
        final Area area;
        ArrayDeque<Saved> imports = new ArrayDeque<>();
        /** Set to look once more, whatever a search under way finds. */
        boolean again;
        private CompletableFuture<ArrayDeque<Saved>> scan;
        private long scanned;
        private boolean announce;
        private int scanX;
        private int scanZ;

        Search(Area area) {
            this.area = area;
        }

        /** Whether all it found was read. */
        boolean done() {
            return !area.store.accepting() || !again && scan == null && scanned != 0 && imports.isEmpty()
                && area.reading.get() == 0 && area.store.pending() == 0;
        }

        /** Looks through the region files for chunks saved since they were last read, now and then. */
        void find(int x, int z, int radius) {
            if (scan != null && scan.isDone()) {
                imports = scan.join();
                scan = null;
                if (imports.size() > 1000) {
                    LOG.info("Reading {} saved chunks for distant terrain; players see more as it goes", imports.size());
                }
                announce = imports.size() > 1000;
                scanned = System.nanoTime();
            }
            if (announce && imports.isEmpty()) {
                announce = false;
                LOG.info("Read all saved chunks for distant terrain within {} chunks", radius);
            }
            boolean moved = Math.max(Math.abs(x - scanX), Math.abs(z - scanZ)) >= RESCAN_DISTANCE;
            if (scan == null && area.store.opened() && (again || scanned == 0 || moved
                    || imports.isEmpty() && System.nanoTime() - scanned > RESCAN_NANOS)) {
                again = false;
                scanX = x;
                scanZ = z;
                scan = CompletableFuture.supplyAsync(() -> area.findSaved(x, z, radius), readers)
                    .exceptionally(error -> new ArrayDeque<>());
            }
        }
    }

    /** One dimension: its tiles, and when each chunk in them had been saved. */
    private final class Area {
        final ServerLevel level;
        final VoxelStore store;
        private final Path regions;
        private final Path timesFile;
        /** When a chunk had been saved as it was last read, in seconds; reading marks it at once. */
        private final Long2IntOpenHashMap times = new Long2IntOpenHashMap();
        private final AtomicInteger reading = new AtomicInteger();
        private boolean warned;

        Area(ServerLevel level) {
            this.level = level;
            var root = server.getWorldPath(LevelResource.ROOT);
            var id = level.dimension().identifier();
            regions = DimensionType.getStorageFolder(level.dimension(), root).resolve("region");
            // Block numbers change with the version and mods, and are part of the name as on clients.
            var folder = root.resolve("amethyst-terrain").resolve((id.getNamespace() + "_" + id.getPath())
                .replaceAll("[^a-zA-Z0-9_.-]", "_") + "-v" + VoxelData.FORMAT + "-" + Integer.toHexString(blocks));
            store = new VoxelStore(folder, level.getMinY(), level.getHeight());
            timesFile = folder.resolve("times.bin");
            store.afterStoring(() -> {
                try {
                    if (!Files.isRegularFile(timesFile)) return;
                    var buffer = ByteBuffer.wrap(Files.readAllBytes(timesFile));
                    synchronized (times) {
                        while (buffer.remaining() >= 12) times.put(buffer.getLong(), buffer.getInt());
                    }
                } catch (IOException exception) {
                    LOG.warn("Could not read {}", timesFile, exception);
                }
            });
        }

        private boolean newer(Saved chunk) {
            synchronized (times) {
                return times.get(ChunkPos.pack(chunk.x, chunk.z)) != chunk.time;
            }
        }

        /** Chunks around a point saved since they were read, nearest first. */
        ArrayDeque<Saved> findSaved(int x, int z, int radius) {
            var found = new ArrayList<Saved>();
            if (!Files.isDirectory(regions)) return new ArrayDeque<>();
            try (var files = Files.list(regions)) {
                for (var file : (Iterable<Path>) files::iterator) {
                    var match = REGION.matcher(file.getFileName().toString());
                    if (!match.matches()) continue;
                    long regionX = Long.parseLong(match.group(1));
                    long regionZ = Long.parseLong(match.group(2));
                    if (Math.max(Math.abs(regionX * 32 + 16 - x), Math.abs(regionZ * 32 + 16 - z)) > radius + 16) continue;
                    for (var chunk : chunks(file, (int) regionX, (int) regionZ)) {
                        long dx = chunk.x - x;
                        long dz = chunk.z - z;
                        if (dx * dx + dz * dz <= (long) radius * radius && newer(chunk)) found.add(chunk);
                    }
                }
            } catch (IOException exception) {
                LOG.warn("Could not list {}", regions, exception);
            }
            found.sort(Comparator.comparingLong(chunk ->
                (long) (chunk.x - x) * (chunk.x - x) + (long) (chunk.z - z) * (chunk.z - z)));
            return new ArrayDeque<>(found);
        }

        /** Starts reading some of the chunks a viewer's scan found. */
        void read(ArrayDeque<Saved> imports) {
            while (reading.get() < MAX_READING && store.pending() < MAX_CONVERTED) {
                var next = imports.poll();
                if (next == null) return;
                if (!newer(next)) continue;
                long key = ChunkPos.pack(next.x, next.z);
                synchronized (times) {
                    times.put(key, next.time);
                }
                reading.incrementAndGet();
                try {
                    level.getChunkSource().chunkMap.read(new ChunkPos(next.x, next.z))
                        .thenAcceptAsync(tag -> {
                            var chunk = tag.isEmpty() ? null
                                : SavedChunk.decode(level, new ChunkPos(next.x, next.z), tag.get());
                            if (chunk != null) {
                                store.submit(new VoxelStore.Column(next.x, next.z,
                                    Voxelizer.voxelize(chunk.getSections(), store.worldHeight,
                                        level.getSeaLevel() - store.minY, this::number)));
                            }
                            store.afterStoring(() -> written(key, next.time));
                        }, readers).whenComplete((ignored, error) -> done(next, error));
                } catch (RuntimeException error) {
                    done(next, error);
                }
            }
        }

        private void done(Saved chunk, Throwable error) {
            reading.decrementAndGet();
            if (error != null && !warned && !closed) {
                warned = true;
                LOG.warn("Could not read chunk {}, {}", chunk.x, chunk.z, error);
            }
        }

        private int number(Holder<Biome> biome) {
            return biome.unwrapKey().map(key -> store.biomes.number(key.identifier().toString())).orElse(0);
        }

        /** Remembers across restarts that a chunk was read; only once its voxels are stored. */
        private void written(long key, int time) {
            // What was still waiting was dropped, so the chunk is read again next time.
            if (!store.accepting()) return;
            try {
                Files.write(timesFile, ByteBuffer.allocate(12).putLong(key).putInt(time).array(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException exception) {
                LOG.debug("Could not write {}", timesFile, exception);
            }
        }

        void close() {
            store.close();
        }
    }

    /** The chunks in a region file and when each was saved, from the two tables at its start. */
    static List<Saved> chunks(Path file, int regionX, int regionZ) {
        var result = new ArrayList<Saved>();
        try (var input = new RandomAccessFile(file.toFile(), "r")) {
            if (input.length() < 8192) return result;
            var header = new byte[8192];
            input.readFully(header);
            var tables = ByteBuffer.wrap(header);
            for (int i = 0; i < 1024; i++) {
                if (tables.getInt(4 * i) == 0) continue;
                // Zero would look like a chunk that was never read.
                int time = tables.getInt(4096 + 4 * i);
                result.add(new Saved(regionX * 32 + (i & 31), regionZ * 32 + (i >> 5), time == 0 ? 1 : time));
            }
        } catch (IOException exception) {
            LOG.debug("Could not read {}", file, exception);
        }
        return result;
    }
}
