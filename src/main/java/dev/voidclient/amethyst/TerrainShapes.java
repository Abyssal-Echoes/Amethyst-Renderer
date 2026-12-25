package dev.voidclient.amethyst;

import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.CRC32;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.slf4j.LoggerFactory;

/**
 * An independent, read-only view of the seed. One short per chunk corner, including the shared east/south
 * edges. Never adds tickets, creates ChunkAccess objects, or marks a chunk known in the detailed voxel store.
 */
final class TerrainShapes implements AutoCloseable {
    static final int SIDE = 128; // chunks, aligned with the largest voxel unit
    static final int STRIDE = SIDE + 1;
    // File length identifies the grid.
    static int pitch(long distanceSquared) {
        return distanceSquared < 384L * 384 ? 1 : distanceSquared < 896L * 896 ? 2 : 4;
    }

    private static int bytes(int pitch) {
        int side = SIDE / pitch + 1;
        return side * side * Short.BYTES + Integer.BYTES;
    }
    private static final int WORKERS = Math.clamp(Runtime.getRuntime().availableProcessors() / 3, 1, 8);

    interface Sampler {
        short at(int blockX, int blockZ);
    }

    /** Nine bits of elevation and a small climate palette for the material of the surface. */
    static short sample(int height, float temperature, float moisture) {
        int heat = Math.clamp(Math.round(temperature * 8) + 8, 0, 15);
        int humidity = Math.clamp(Math.round(moisture * 4) + 4, 0, 7);
        return (short) (Math.clamp(height + 64, 0, 511) | heat << 9 | humidity << 13);
    }

    static int height(short sample) {
        return (sample & 511) - 64;
    }

    record Position(int x, int z) {
        long distanceSquared(int cx, int cz) {
            long dx = Math.max(0, Math.max(x * SIDE - cx, cx - (x * SIDE + SIDE - 1)));
            long dz = Math.max(0, Math.max(z * SIDE - cz, cz - (z * SIDE + SIDE - 1)));
            return dx * dx + dz * dz;
        }
    }

    record Tile(short[] samples, int sea, int pitch, Sampler relief, TerrainBiomes biomes) {
        Tile(short[] samples, int sea, int pitch, Sampler relief) {
            this(samples, sea, pitch, relief, null);
        }

        Tile(short[] samples, int sea) {
            this(samples, sea, 1, null);
        }

        /** Relative chunk coordinates, including the shared corner at 128. Mixed-detail units
         * can need a smaller step than the stored grid, particularly with generation off. */
        short at(int x, int z) {
            int stride = SIDE / pitch + 1;
            int base = z / pitch * stride + x / pitch;
            int u = x % pitch, v = z % pitch;
            if ((u | v) == 0) return samples[base];
            int right = u == 0 ? 0 : 1, down = v == 0 ? 0 : stride;
            int n = (pitch - u) * height(samples[base]) + u * height(samples[base + right]);
            int s = (pitch - u) * height(samples[base + down]) + u * height(samples[base + down + right]);
            int h = Math.round(((pitch - v) * n + v * s) / (float) (pitch * pitch));
            int nearest = base + (2 * v >= pitch ? stride : 0) + (2 * u >= pitch ? 1 : 0);
            return (short) ((samples[nearest] & ~511) | (h + 64));
        }
    }

    record Progress(int x, int z, int radius, int ready, int total, int failed, boolean pinned,
            boolean generating, boolean menu, boolean finished) {
        String state() {
            if (finished && failed > 0) return "Failed tiles: " + failed;
            if (ready == total) return "Complete";
            if (!generating) return finished ? "Automatic generation off" : "Reading cache";
            if (menu) return "Low priority";
            return pinned ? "Pre-generating" : "Generating";
        }
    }

    private static final class Job {
        final int x, z, radius;
        final boolean generate;
        final List<Position> order;
        final long started = System.nanoTime();
        int cursor, finished, ready, failed;
        boolean pinned;

        Job(int x, int z, int radius, boolean generate, boolean pinned) {
            this.x = x;
            this.z = z;
            this.radius = radius;
            this.generate = generate;
            this.pinned = pinned;
            order = positions(x, z, radius);
        }
    }

    final Path folder;
    private final int sea;
    private final Sampler sampler;
    private final Sampler relief;
    private final TerrainBiomes biomes;
    private final ConcurrentHashMap<Position, Tile> tiles = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(WORKERS, Thread.ofPlatform()
        .daemon(true).priority(Thread.MIN_PRIORITY).name("Amethyst shape ", 0).factory());
    private volatile Job job;
    private int limit;
    private boolean menu;
    private boolean closed;

    static TerrainShapes create(ServerLevel level, Path folder) {
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        if (generator instanceof FlatLevelSource flat) {
            int y = flat.getBaseHeight(0, 0, Heightmap.Types.WORLD_SURFACE_WG, level, source.randomState());
            return y <= level.getMinY() || y < -64 || y > 447 ? null :
                new TerrainShapes(folder.resolve("flat-" + y), -4096, (x, z) -> sample(y, 0, 0));
        }
        if (!(generator instanceof NoiseBasedChunkGenerator noise)
                || !(noise.stable(NoiseGeneratorSettings.OVERWORLD) || noise.stable(NoiseGeneratorSettings.LARGE_BIOMES)
                    || noise.stable(NoiseGeneratorSettings.AMPLIFIED))) {
            return null;
        }
        var settings = noise.generatorSettings().value();
        var depth = source.randomState().getSampler(settings.noiseRouter().depth());
        // Vanilla Overworld depth = offset(x,z) + 1 - y/128. Solve for its zero crossing, from high up: data packs
        // such as Tectonic limit depth to 1.3, which seen from y 0 cut every mountain off at y 166. This retains
        // continentalness, erosion and ridges without evaluating 3D density, caves, vegetation or structures.
        var contexts = ThreadLocal.withInitial(() -> SamplerContext.builder().enableCaches().build());
        String type = noise.generatorSettings().unwrapKey().orElseThrow().identifier().getPath();
        // Use the generator's seeded pre-cave density for the innermost levels of detail.
        boolean amplified = noise.stable(NoiseGeneratorSettings.AMPLIFIED);
        var functions = amplified ? NoiseRouterData.AMPLIFIED_OVERWORLD_FUNCTIONS
            : noise.stable(NoiseGeneratorSettings.LARGE_BIOMES) ? NoiseRouterData.LARGE_OVERWORLD_FUNCTIONS
            : NoiseRouterData.OVERWORLD_FUNCTIONS;
        var field = level.registryAccess().lookupOrThrow(Registries.DENSITY_FUNCTION).get(functions.slopedCheese());
        var ground = groundFunction(level.registryAccess(), settings.noiseRouter().finalDensity(),
            field.map(Holder::value).orElse(null));
        var density = ground == null ? null : source.randomState().getSampler(ground);
        // Samples hold heights up to 447, reached only in worlds taller than the game's own.
        int top = Math.clamp(level.getMaxY(), 319, 447);
        // Biomes are resolved when the surface is meshed. Avoid sampling temperature and vegetation
        // twice. A neutral fallback palette keeps these heights readable by older caches.
        Sampler overview = (x, z) -> sample(
            Math.clamp(Math.round(256 + depth.sampleValue(contexts.get(), x, 256, z) * 128.0F), -64, top), 0, 0);
        Sampler fine = density == null ? overview : (x, z) -> {
            short base = overview.at(x, z);
            int y = surface(density, contexts.get(), x, z, height(base), top);
            if (amplified) y = overhang(density, contexts.get(), x, z, y, top);
            return (short) ((base & ~511) | (y + 64));
        };
        // The same settings name can mean other terrain once a data pack is added or updated. The heights at a few
        // fixed places tell them apart, so shapes saved from the old terrain are not shown for the new one.
        // Fine heights count only where they can differ from the game's own function, so vanilla keeps its shapes.
        // Depth alone leaves the peaks out of such land, so there the fine heights serve far away too.
        // Amplified land is mostly far higher than depth says as well.
        boolean own = density != null && (amplified
            || ground != field.map(Holder::value).orElse(null));
        Sampler far = own ? fine : overview;
        var telling = own || top != 319 ? fine : overview;
        int terrain = 1;
        for (int i = 0; i < 64; i++) {
            terrain = 31 * terrain + height(telling.at((i & 7) * 4096 - 14_000, (i >> 3) * 4096 - 14_000));
        }
        return new TerrainShapes(folder.resolve(type + "-" + Integer.toHexString(terrain)), noise.getSeaLevel(), far, fine,
            TerrainBiomes.create(generator, source.randomState(), level.getSeed(), level, level.registryAccess()));
    }

    /**
     * The function that gives a world's land its shape before caves are cut: the nearest one named sloped_cheese that
     * its final density is made from. Data packs may build theirs elsewhere, as Tectonic does in tectonic:sloped_cheese
     * while the game's own stays registered and describes other land; with Terralith on top the game's is used again.
     */
    static DensityFunction groundFunction(
            HolderLookup.Provider registries,
            DensityFunction finalDensity,
            DensityFunction usual) {
        var functions = registries.lookupOrThrow(Registries.DENSITY_FUNCTION);
        var ops = registries.createSerializationContext(JsonOps.INSTANCE);
        var codec = DensityFunction.CODEC;
        var seen = new HashSet<String>();
        var queue = new ArrayDeque<DensityFunction>();
        queue.add(finalDensity);
        while (!queue.isEmpty()) {
            var json = codec.encodeStart(ops, queue.poll()).result().orElse(null);
            var names = new ArrayList<String>();
            names(json, names);
            for (String name : names) {
                var id = Identifier.tryParse(name);
                if (id == null || !seen.add(name)) continue;
                var function = functions.get(ResourceKey.create(Registries.DENSITY_FUNCTION, id));
                if (function.isEmpty()) continue;
                if (id.getPath().endsWith("sloped_cheese")) return function.get().value();
                queue.add(function.get().value());
            }
        }
        return usual;
    }

    private static void names(JsonElement json, List<String> names) {
        if (json == null) return;
        if (json.isJsonObject()) {
            json.getAsJsonObject().asMap().forEach((key, value) -> {
                if (!key.equals("type")) names(value, names);
            });
        } else if (json.isJsonArray()) {
            json.getAsJsonArray().forEach(value -> names(value, names));
        } else if (json.isJsonPrimitive() && json.getAsJsonPrimitive().isString()) {
            names.add(json.getAsString());
        }
    }

    /** Follow the vertical eight-block noise lattice and interpolate the first solid/air crossing.
     * Bounded by the world's height even for unusual seeds. Avoids cave, ore, structure and feature passes. */
    static int surface(DensitySampler density, SamplerContext context, int x, int z, int guess) {
        return surface(density, context, x, z, guess, 319);
    }

    private static int surface(DensitySampler density, SamplerContext context, int x, int z, int guess, int top) {
        int y = Math.floorDiv(guess, 8) * 8;
        float value = density.sampleValue(context, x, y, z);
        int direction = value > 0 ? 8 : -8;
        // Most columns need a step or two. Tectonic's peaks stand 80 blocks and more above what depth says.
        while (true) {
            int next = y + direction;
            if (next < -64 || next > top + 1) break;
            float other = density.sampleValue(context, x, next, z);
            if ((value > 0) != (other > 0)) {
                return Math.clamp((int) Math.ceil(y + direction * value / (value - other)), -64, top);
            }
            y = next;
            value = other;
        }
        return Math.clamp(y, -64, top);
    }

    /** Amplified cliffs lean over open air, where the first crossing can lie far below the ground seen from above. */
    static int overhang(DensitySampler density, SamplerContext context, int x, int z, int found, int top) {
        int best = found;
        int last = Math.min(top, found + 96);
        for (int y = Math.floorDiv(found, 8) * 8 + 16; y <= last; y += 8) {
            if (y > best && density.sampleValue(context, x, y, z) > 0) best = surface(density, context, x, z, y, top);
        }
        return best;
    }

    TerrainShapes(Path folder, int sea, Sampler sampler) {
        this(folder, sea, sampler, null, null);
    }

    private TerrainShapes(Path folder, int sea, Sampler sampler, Sampler relief, TerrainBiomes biomes) {
        this.biomes = biomes;
        this.relief = relief;
        this.folder = folder;
        this.sea = sea;
        this.sampler = sampler;
        for (int i = 0; i < WORKERS; i++) {
            int index = i;
            pool.execute(() -> run(index));
        }
    }

    static List<Position> positions(int cx, int cz, int radius) {
        var order = new ArrayList<Position>();
        for (int z = Math.floorDiv(cz - radius, SIDE); z <= Math.floorDiv(cz + radius, SIDE); z++) {
            for (int x = Math.floorDiv(cx - radius, SIDE); x <= Math.floorDiv(cx + radius, SIDE); x++) {
                var p = new Position(x, z);
                if (p.distanceSquared(cx, cz) <= (long) radius * radius) order.add(p);
            }
        }
        order.sort(Comparator.comparingLong(p -> p.distanceSquared(cx, cz)));
        return order;
    }

    TerrainBiomes biomes() {
        return biomes;
    }

    int sea() {
        return sea;
    }

    /** The height of the land at a block, as the far terrain shows it. Any thread. */
    int height(int blockX, int blockZ) {
        return height(sampler.at(blockX, blockZ));
    }

    Tile tile(int chunkX, int chunkZ) {
        return tiles.get(new Position(Math.floorDiv(chunkX, SIDE), Math.floorDiv(chunkZ, SIDE)));
    }

    synchronized Progress progress() {
        var j = job;
        return j == null ? null : new Progress(j.x, j.z, j.radius, j.ready, j.order.size(), j.failed, j.pinned,
            j.generate, menu, j.finished == j.order.size());
    }

    synchronized void update(int x, int z, int radius, boolean automatic, boolean menu, int budget) {
        if (closed) return;
        this.menu = menu;
        int workers = Math.clamp(budget, 1, menu ? Math.min(WORKERS, 2) : WORKERS);
        if (workers != limit) {
            limit = workers;
            notifyAll();
        }
        var j = job;
        if (j != null && j.radius == radius) {
            if (j.pinned && j.finished < j.order.size()) return;
            int slack = Math.max(2, radius / 32);
            if ((j.generate == automatic || !automatic && j.finished == j.order.size())
                    && Math.abs(x - j.x) <= slack && Math.abs(z - j.z) <= slack) return;
        }
        start(x, z, radius, automatic, false);
    }

    synchronized void start(int x, int z, int radius, boolean generate, boolean pin) {
        if (closed) return;
        job = new Job(x, z, radius, generate, pin);
        // Keep RAM proportional to a single view even after flying or teleporting across the world.
        tiles.keySet().retainAll(new HashSet<>(job.order));
        notifyAll();
    }

    private void run(int index) {
        try {
            while (true) {
                Job j;
                Position p;
                synchronized (this) {
                    while (!closed && (index >= limit || job == null || job.cursor >= job.order.size())) wait();
                    if (closed) return;
                    j = job;
                    p = j.order.get(j.cursor++);
                }
                Tile tile = tiles.get(p);
                boolean failed = false;
                try {
                    int spacing = pitch(p.distanceSquared(j.x, j.z));
                    if (tile == null || j.generate && tile.pitch > spacing) tile = load(j, p, spacing);
                } catch (IOException | RuntimeException error) {
                    failed = true;
                    synchronized (this) {
                        if (j.failed == 0) LoggerFactory.getLogger("Amethyst Renderer")
                            .warn("Could not cache terrain shape {}", p, error);
                    }
                }
                synchronized (this) {
                    if (job != j) continue;
                    if (tile != null) {
                        tiles.put(p, tile);
                        j.ready++;
                    }
                    if (failed) j.failed++;
                    if (++j.finished == j.order.size()) {
                        j.pinned = false;
                        LoggerFactory.getLogger("Amethyst Renderer").info(
                            "Terrain shapes: {}/{} tiles ready, {} failed, radius {} in {} ms", j.ready,
                            j.finished, j.failed, j.radius, (System.nanoTime() - j.started) / 1_000_000L);
                    }
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private Tile load(Job j, Position p, int spacing) throws IOException {
        var path = folder.resolve(p.x + "." + p.z + ".bin");
        var crc = new CRC32();
        if (Files.isRegularFile(path)) {
            long length = Files.size(path);
            for (int step = 1; step <= (j.generate ? spacing : 4); step *= 2) {
                if (length != bytes(step)) continue;
                var data = Files.readAllBytes(path);
                if (data.length != length) break;
                crc.update(data, 0, data.length - 4);
                var input = ByteBuffer.wrap(data);
                if (input.getInt(data.length - 4) == (int) crc.getValue()) {
                    var heights = new short[(data.length - 4) / 2];
                    input.asShortBuffer().get(heights);
                    return new Tile(heights, sea, step, relief, biomes);
                }
            }
        }
        if (!j.generate || job != j) return null;
        int stride = SIDE / spacing + 1;
        var heights = new short[stride * stride];
        for (int z = 0; z < stride; z++) {
            if (job != j) return null;
            for (int x = 0; x < stride; x++) {
                heights[z * stride + x] = sampler.at((p.x * SIDE + x * spacing) * 16,
                    (p.z * SIDE + z * spacing) * 16);
            }
        }
        int bytes = bytes(spacing);
        var output = ByteBuffer.allocate(bytes);
        output.asShortBuffer().put(heights);
        crc.reset();
        crc.update(output.array(), 0, bytes - 4);
        output.putInt(bytes - 4, (int) crc.getValue());
        Files.createDirectories(folder);
        var pending = Files.createTempFile(folder, "shape", ".tmp");
        try {
            Files.write(pending, output.array());
            Files.move(pending, path, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
        return new Tile(heights, sea, spacing, relief, biomes);
    }

    @Override
    public synchronized void close() {
        closed = true;
        job = null;
        tiles.clear();
        notifyAll();
        pool.shutdown();
    }
}
