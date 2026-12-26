package dev.voidclient.amethyst;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.TreeMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.LoggerFactory;

/**
 * For development only: generates every chunk within a radius of a point in singleplayer, logs how long it took
 * and a fingerprint of the generated blocks and biomes, then quits. Comparing the fingerprint between builds shows
 * whether a generation change kept worlds identical. Off unless {@code -Damethyst.debug.genBench=RADIUS} is given;
 * {@code RADIUS@chunkX,chunkZ} picks the centre, which should be terrain the save has never generated.
 */
final class GenerationBenchmark {
    private static final String SPEC = System.getProperty("amethyst.debug.genBench", "");
    /** Seconds after joining that generation starts, so the world has settled. */
    private static final double START_AT = Double.parseDouble(System.getProperty("amethyst.debug.genBenchAt", "8"));
    /** Another dimension to generate in, such as minecraft:the_nether. */
    private static final String DIMENSION = System.getProperty("amethyst.debug.genBenchDimension", "");
    // Terrain is deterministic before neighbouring decoration jobs can overlap. Light is useful on a fixed input.
    private static ChunkStatus checkStatus() {
        return switch (System.getProperty("amethyst.debug.genCheck", "features")) {
            case "terrain" -> ChunkStatus.TERRAIN;
            case "light" -> ChunkStatus.LIGHT;
            default -> ChunkStatus.FEATURES;
        };
    }
    private static boolean started;
    private static volatile boolean finished;

    private GenerationBenchmark() {}

    static void tick(Minecraft minecraft, double elapsed) {
        if (SPEC.isBlank()) return;
        if (finished) {
            finished = false;
            minecraft.stop();
            return;
        }
        var job = decorating;
        var server = minecraft.getSingleplayerServer();
        if (job != null && server != null && !checking) {
            checking = true;
            server.execute(() -> {
                try {
                    check(job);
                } finally {
                    checking = false;
                }
            });
        }
        if (started || elapsed < START_AT) return;
        if (server == null || minecraft.level == null) return;
        started = true;
        String[] parts = SPEC.split("@");
        int radius = Integer.parseInt(parts[0].trim());
        int centerX = 40_000;
        int centerZ = 40_000;
        if (parts.length > 1) {
            String[] xz = parts[1].split(",");
            centerX = Integer.parseInt(xz[0].trim());
            centerZ = Integer.parseInt(xz[1].trim());
        }
        var dimension = DIMENSION.isBlank() ? minecraft.level.dimension()
            : ResourceKey.create(Registries.DIMENSION,
                Identifier.parse(DIMENSION));
        var center = new ChunkPos(centerX, centerZ);
        var log = LoggerFactory.getLogger("Amethyst Renderer");
        server.execute(() -> {
            var level = server.getLevel(dimension);
            long start = System.nanoTime();
            long cpuStart = cpuNanos();
            log.info("GENBENCH start radius {} at chunk {} in {}, {} threads", radius, center, dimension.identifier(),
                Runtime.getRuntime().availableProcessors());
            level.getChunkSource().addTicketAndLoadWithRadius(TicketType.FORCED, center, radius)
                .whenCompleteAsync((result, error) -> {
                    double seconds = (System.nanoTime() - start) * 1.0e-9;
                    int chunks = (2 * radius + 1) * (2 * radius + 1);
                    if (error != null) log.error("GENBENCH failed", error);
                    log.info(String.format(Locale.ROOT,
                        "GENBENCH done: %d chunks in %.2f s, %.1f chunks/s, %.1f cores busy on average", chunks, seconds,
                        chunks / seconds, (cpuNanos() - cpuStart) * 1.0e-9 / seconds));
                    decorate(level, new ChunkPos(-center.x(), center.z()), radius);
                }, server);
        });
    }

    /**
     * Decorates an area without letting it tick, since ticking (flowing water, spreading grass) changes blocks
     * differently on every run. {@link #tick} then checks it once a client tick until it is done.
     */
    private static void decorate(ServerLevel level, ChunkPos center, int radius) {
        // One ticket per chunk at exactly the decoration level: a single wide ticket would raise the middle of the
        // area to ticking chunks.
        ChunkStatus target = checkStatus();
        int ticket = ChunkLevel.byStatus(target);
        for (int z = center.z() - radius; z <= center.z() + radius; z++) {
            for (int x = center.x() - radius; x <= center.x() + radius; x++) {
                level.getChunkSource().addTicket(new Ticket(TicketType.FORCED, ticket), new ChunkPos(x, z));
            }
        }
        decorating = new Decorating(level, center, radius, System.nanoTime(), cpuNanos(), target);
    }

    private record Decorating(ServerLevel level, ChunkPos center, int radius, long start, long cpuStart, ChunkStatus target) {}

    private static volatile Decorating decorating;
    private static volatile boolean checking;
    private static long lastProgress;

    private static void check(Decorating job) {
        var log = LoggerFactory.getLogger("Amethyst Renderer");
        var source = job.level().getChunkSource();
        int ready = 0;
        int total = 0;
        for (int z = job.center().z() - job.radius(); z <= job.center().z() + job.radius(); z++) {
            for (int x = job.center().x() - job.radius(); x <= job.center().x() + job.radius(); x++) {
                total++;
                var holder = source.chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(x, z));
                if (holder == null) continue;
                if (holder.getChunkIfPresent(job.target()) != null) {
                    ready++;
                } else {
                    // A ticket only allows generation; this asks for it. Repeated calls reuse the request.
                    holder.scheduleChunkGenerationTask(job.target(), source.chunkMap);
                }
            }
        }
        if (ready < total) {
            if (System.nanoTime() - lastProgress > 2_000_000_000L) {
                lastProgress = System.nanoTime();
                log.info("GENBENCH decorating {}/{}", ready, total);
            }
            return;
        }
        decorating = null;
        double seconds = (System.nanoTime() - job.start()) * 1.0e-9;
        log.info(String.format(Locale.ROOT, "GENBENCH decorated: radius %d in %.2f s (%s, %.2f CPU s)",
            job.radius(), seconds, job.target(), (cpuNanos() - job.cpuStart()) * 1.0e-9));
        long hashStart = System.nanoTime();
        log.info("GENHASH {} ({} ms)", fingerprint(source, job.center(), job.radius() - 1),
            (System.nanoTime() - hashStart) / 1_000_000);
        finished = true;
    }

    /** Block states and biomes of every loaded chunk in the area, mixed into one number. */
    static String fingerprint(ServerChunkCache source, ChunkPos center, int radius) {
        long blocks = 0;
        long biomes = 0;
        long sky = 0;
        long emitted = 0;
        long heightmaps = 0;
        long postProcessing = 0;
        ChunkStatus target = checkStatus();
        int missing = 0;
        var lines = new StringBuilder();
        for (int z = center.z() - radius; z <= center.z() + radius; z++) {
            for (int x = center.x() - radius; x <= center.x() + radius; x++) {
                var holder = source.chunkMap.getUpdatingChunkIfPresent(ChunkPos.pack(x, z));
                ChunkAccess chunk = holder == null ? null : holder.getChunkIfPresent(target);
                if (chunk == null) {
                    missing++;
                    continue;
                }
                long chunkBlocks = 0x9E3779B97F4A7C15L * (31L * x + z);
                long chunkBiomes = chunkBlocks;
                var counts = new TreeMap<Integer, Integer>();
                var sections = chunk.getSections();
                if (target == ChunkStatus.TERRAIN) {
                    for (var entry : chunk.getHeightmaps()) {
                        heightmaps = mix(heightmaps + entry.getKey().ordinal());
                        for (long word : entry.getValue().getRawData()) heightmaps = mix(heightmaps + word);
                    }
                    for (var offsets : chunk.getPostProcessing()) {
                        postProcessing = mix(postProcessing + (offsets == null ? -1 : offsets.size()));
                        if (offsets != null) {
                            for (int i = 0; i < offsets.size(); i++) postProcessing = mix(postProcessing + offsets.getShort(i));
                        }
                    }
                }
                if (target == ChunkStatus.LIGHT) {
                    var engine = source.getLightEngine();
                    for (int s = -1; s <= sections.length; s++) {
                        var pos = SectionPos.of(x, chunk.getMinSectionY() + s, z);
                        sky = mix(sky + layerHash(engine.getLayerListener(LightLayer.SKY).getDataLayerData(pos)));
                        emitted = mix(emitted + layerHash(engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos)));
                    }
                }
                for (int s = 0; s < sections.length; s++) {
                    var section = sections[s];
                    for (int i = 0; i < 4096; i++) {
                        var state = section.getBlockState(i & 15, i >> 8, (i >> 4) & 15);
                        int id = Block.getId(state);
                        chunkBlocks = mix(chunkBlocks + id);
                        counts.merge(id, 1, Integer::sum);
                    }
                    for (int i = 0; i < 64; i++) {
                        var biome = SectionBiomes.biome(section, i & 3, i >> 4, (i >> 2) & 3);
                        chunkBiomes = mix(chunkBiomes + biome.unwrapKey().map(key -> key.identifier().hashCode()).orElse(0));
                    }
                }
                blocks += chunkBlocks;
                biomes += chunkBiomes;
                lines.append(x).append(' ').append(z).append(' ').append(Long.toHexString(chunkBlocks));
                counts.forEach((id, count) -> lines.append(' ').append(id).append(':').append(count));
                lines.append('\n');
            }
        }
        var names = new StringBuilder();
        for (var state : Block.BLOCK_STATE_REGISTRY) {
            names.append(Block.getId(state)).append(' ').append(state).append('\n');
        }
        try {
            Files.writeString(Path.of("blockids.txt"), names);
            Files.writeString(Path.of("genhash.txt"), lines);
        } catch (IOException ignored) {
        }
        return String.format(Locale.ROOT, "blocks %016x biomes %016x missing %d", blocks, biomes, missing)
            + (target == ChunkStatus.TERRAIN ? String.format(" heights %016x post %016x", heightmaps, postProcessing) : "")
            + (target == ChunkStatus.LIGHT ? String.format(" sky %016x emitted %016x", sky, emitted) : "");
    }

    private static long layerHash(DataLayer layer) {
        if (layer == null) return -1;
        long hash = 1;
        for (byte b : layer.copy().getData()) hash = mix(hash + b);
        return hash;
    }

    /** CPU time used by the whole game so far. */
    private static long cpuNanos() {
        var os = ManagementFactory.getOperatingSystemMXBean();
        return os instanceof OperatingSystemMXBean bean ? bean.getProcessCpuTime() : 0L;
    }

    private static long mix(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        return value;
    }
}
