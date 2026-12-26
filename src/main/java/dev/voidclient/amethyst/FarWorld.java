package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.LoggerFactory;

/**
 * The land past the reach of {@link VoxelLod}, up to the edge of the world. Square tiles of a height field, each split
 * into four while the camera is near, so that every doubling of the distance costs the same. Heights and colors come
 * straight from the seed; land this far away was hardly ever visited, and what players built there is smaller than a
 * pixel. Tiles are made anew in every session.
 */
final class FarWorld implements AutoCloseable {
    /** Cells along one side of a tile. */
    static final int CELLS = 64;
    /** Rows of vertices: one more than cells, and one on each side that hangs down to close gaps to other levels. */
    static final int ROWS = CELLS + 3;
    /** A tile is split while the camera is closer than this many times its size. */
    private static final double SPLIT = 2.5;
    /** The size of a tile of level 0, in blocks. */
    private static final int SMALLEST = 2048;
    /** The level whose four tiles around the origin hold the whole world. */
    static final int TOP = 14;
    private static final int VERTEX_BYTES = 16;
    private static final long PLAN_INTERVAL = 100_000_000L;
    private static final int THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() / 4, 1, 6);
    private static final int MAX_BUILDS = THREADS * 2;
    private static final int UPLOADS = 8;
    private static final long KEEP_NANOS = 10_000_000_000L;
    private static final ExecutorService BUILDER = Executors.newFixedThreadPool(THREADS, Thread.ofPlatform()
        .name("Amethyst far world ", 0).daemon(true).priority(Thread.MIN_PRIORITY).factory());

    record Key(int level, int x, int z) {
        long size() {
            return (long) SMALLEST << level;
        }

        Key child(int i) {
            return new Key(level - 1, x * 2 + (i & 1), z * 2 + (i >> 1));
        }
    }

    private static final class Tile {
        final Key key;
        GpuBuffer buffer;
        /** The same points for shader packs, which light the land themselves; see {@link #points}. */
        GpuBuffer points;
        boolean building;
        boolean failed;
        float low;
        float high;
        long lastWanted;
        double distance;
        GpuBufferSlice transform;
        Vector3f offset;
        Matrix4f parameters;

        Tile(Key key) {
            this.key = key;
        }

        void close() {
            if (buffer != null) buffer.close();
            if (points != null) TexelViews.close(points);
            buffer = points = null;
        }
    }

    /** A tile's vertices, and its points for shader packs: height, land color and material, water, water's tile. */
    record Mesh(ByteBuffer vertices, ByteBuffer points, float low, float high) {}

    private record Result(int generation, Tile tile, Mesh mesh) {}

    private final HashMap<Key, Tile> tiles = new HashMap<>();
    private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
    private final ArrayList<Tile> shown = new ArrayList<>();
    private final ArrayList<Tile> visible = new ArrayList<>();
    private final ArrayList<Tile> missing = new ArrayList<>();
    private volatile int generation;
    private int builds;
    private long nextPlan;
    private GpuBuffer indices;
    private boolean pipelineFailed;
    private Matrix4f drawRotation;
    private Vector4f drawLight;

    /** Tiles drawn in this frame, for the debug screen. */
    int drawnCount() {
        return visible.size();
    }

    int tileCount() {
        return tiles.size();
    }

    boolean complete() {
        return !tiles.isEmpty() && missing.isEmpty() && builds == 0;
    }

    static double nearest(Key key, double cameraX, double cameraZ) {
        double size = key.size(), minX = key.x * size, minZ = key.z * size;
        double dx = Math.max(0.0, Math.max(minX - cameraX, cameraX - minX - size));
        double dz = Math.max(0.0, Math.max(minZ - cameraZ, cameraZ - minZ - size));
        return Math.sqrt(dx * dx + dz * dz);
    }

    private static double farthest(Key key, double cameraX, double cameraZ) {
        double size = key.size(), minX = key.x * size, minZ = key.z * size;
        double dx = Math.max(Math.abs(minX - cameraX), Math.abs(minX + size - cameraX));
        double dz = Math.max(Math.abs(minZ - cameraZ), Math.abs(minZ + size - cameraZ));
        return Math.sqrt(dx * dx + dz * dz);
    }

    /**
     * How far from the point below the camera the near terrain starts to fade out, which goes by the distance from the
     * camera itself.
     */
    static double inner(double near, double cameraY) {
        double fade = near * HorizonPipeline.FADE_START;
        return Math.sqrt(Math.max(0.0, fade * fade - cameraY * cameraY));
    }

    /** Whether any of a tile lies where this draws: past the near terrain, within reach and inside the world. */
    static boolean needed(Key key, double cameraX, double cameraZ, double near, double far) {
        double size = key.size();
        return farthest(key, cameraX, cameraZ) > near && nearest(key, cameraX, cameraZ) < far
            && key.x * size < Level.MAX_LEVEL_SIZE && (key.x + 1) * size > -Level.MAX_LEVEL_SIZE
            && key.z * size < Level.MAX_LEVEL_SIZE && (key.z + 1) * size > -Level.MAX_LEVEL_SIZE;
    }

    static boolean split(Key key, double cameraX, double cameraZ) {
        return key.level > 0 && nearest(key, cameraX, cameraZ) < SPLIT * key.size();
    }

    /** Chooses the tiles for a camera and readies the ones in view; {@code near} and {@code far} are in blocks. */
    void prepare(TerrainShapes shapes, HorizonView view, double cameraX, double cameraY, double cameraZ, double near,
            double far, Matrix4fc rotation, Vector4f light, long now) {
        visible.clear();
        if (shapes == null || shapes.biomes() == null) return;
        upload(now);
        if (now - nextPlan >= 0) {
            nextPlan = now + PLAN_INTERVAL;
            plan(shapes, cameraX, cameraZ, inner(near, cameraY), far, now);
        }
        var turned = new Matrix4f(rotation);
        for (var tile : shown) {
            double size = tile.key.size();
            double x = tile.key.x * size - cameraX, z = tile.key.z * size - cameraZ;
            if (!view.isVisible(x, tile.low - cameraY, z, x + size, tile.high - cameraY, z + size)) continue;
            tile.offset = new Vector3f((float) x, (float) -cameraY, (float) z);
            tile.parameters = new Matrix4f().m00((float) (size / CELLS)).m02((float) far).m03((float) near);
            visible.add(tile);
        }
        drawRotation = turned;
        drawLight = light;
        refreshTransforms();
    }

    /** Writes this frame's transforms again, as {@link VoxelLod#refreshTransforms}. */
    void refreshTransforms() {
        for (var tile : visible) {
            tile.transform = RenderSystem.getDynamicUniforms().writeTransform(drawRotation, drawLight, tile.offset,
                tile.parameters);
        }
    }

    /** Draws the visible tiles with the shader pack's program set on the pass. */
    void redraw(RenderPass pass, GpuBufferSlice projection) {
        if (visible.isEmpty()) return;
        if (indices == null) indices = indices();
        pass.setUniform("Projection", projection);
        pass.setIndexBuffer(indices, IndexType.SHORT);
        for (var tile : visible) {
            pass.setUniform("DynamicTransforms", tile.transform);
            pass.setUniform("AmethystFaces", tile.points);
            pass.drawIndexed((ROWS - 1) * (ROWS - 1) * 6, 1, 0, 0, 0);
        }
    }

    private void plan(TerrainShapes shapes, double cameraX, double cameraZ, double near, double far, long now) {
        shown.clear();
        missing.clear();
        for (int z = -1; z <= 0; z++) {
            for (int x = -1; x <= 0; x++) {
                var root = new Key(TOP, x, z);
                if (needed(root, cameraX, cameraZ, near, far)) choose(root, cameraX, cameraZ, near, far, now, shown);
            }
        }
        shown.sort(Comparator.comparingDouble(tile -> tile.distance));
        // The coarsest first: a few of them fill the whole view, and the rest sharpen it.
        missing.sort(Comparator.<Tile>comparingInt(tile -> -tile.key.level).thenComparingDouble(tile -> tile.distance));
        for (var tile : missing) {
            if (builds >= MAX_BUILDS) break;
            build(shapes, tile);
        }
        var all = tiles.values().iterator();
        while (all.hasNext()) {
            var tile = all.next();
            if (now - tile.lastWanted > KEEP_NANOS) {
                tile.close();
                all.remove();
            }
        }
    }

    /** Adds the tiles that draw an area, and returns whether they are all there. */
    private boolean choose(Key key, double cameraX, double cameraZ, double near, double far, long now,
            ArrayList<Tile> out) {
        var tile = tiles.computeIfAbsent(key, Tile::new);
        tile.lastWanted = now;
        tile.distance = nearest(key, cameraX, cameraZ);
        // Every level on the way down is made as well: it stands in until the finer ones are ready.
        if (tile.buffer == null && !tile.building && !tile.failed) missing.add(tile);
        if (split(key, cameraX, cameraZ)) {
            int before = out.size();
            boolean whole = true;
            for (int i = 0; i < 4; i++) {
                var child = key.child(i);
                if (needed(child, cameraX, cameraZ, near, far)) {
                    whole &= choose(child, cameraX, cameraZ, near, far, now, out);
                }
            }
            if (whole) return true;
            if (tile.buffer == null) return false;
            out.subList(before, out.size()).clear();
        }
        if (tile.buffer == null) return false;
        out.add(tile);
        return true;
    }

    private void build(TerrainShapes shapes, Tile tile) {
        int owner = generation;
        tile.building = true;
        builds++;
        BUILDER.execute(() -> {
            Mesh mesh = null;
            try {
                if (owner == generation) mesh = mesh(shapes, tile.key);
            } catch (RuntimeException exception) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Could not build the far terrain at {}", tile.key, exception);
            } finally {
                results.add(new Result(owner, tile, mesh));
            }
        });
    }

    private void upload(long now) {
        Result result;
        for (int i = 0; i < UPLOADS && (result = results.poll()) != null; i++) {
            if (result.generation != generation) continue;
            builds--;
            var tile = result.tile;
            tile.building = false;
            tile.failed = result.mesh == null;
            if (result.mesh == null || now - tile.lastWanted > KEEP_NANOS) continue;
            tile.low = result.mesh.low;
            tile.high = result.mesh.high;
            tile.buffer = RenderSystem.getDevice().createBuffer(() -> "Amethyst far terrain",
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, result.mesh.vertices);
            tile.points = TexelViews.keep(RenderSystem.getDevice().createBuffer(() -> "Amethyst far terrain points",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST, result.mesh.points));
            nextPlan = now;
        }
    }

    /** Samples a tile. The corners of its cells carry the colors, which blend across a cell a few pixels wide. */
    static Mesh mesh(TerrainShapes shapes, Key key) {
        long size = key.size();
        int cell = (int) (size / CELLS);
        long originX = key.x * size, originZ = key.z * size;
        int sea = shapes.sea();
        var heights = new int[ROWS * ROWS];
        // One row past the edges, to know the slope there.
        for (int z = 0; z < ROWS; z++) {
            for (int x = 0; x < ROWS; x++) {
                heights[z * ROWS + x] = shapes.height((int) (originX + (long) (x - 1) * cell),
                    (int) (originZ + (long) (z - 1) * cell));
            }
        }
        var out = ByteBuffer.allocateDirect(ROWS * ROWS * VERTEX_BYTES).order(ByteOrder.nativeOrder());
        var points = ByteBuffer.allocateDirect(ROWS * ROWS * VERTEX_BYTES).order(ByteOrder.nativeOrder());
        int waterTile = SurfaceLod.top(Blocks.WATER);
        float low = Float.MAX_VALUE, high = -Float.MAX_VALUE;
        for (int z = 0; z < ROWS; z++) {
            for (int x = 0; x < ROWS; x++) {
                int column = Math.clamp(x, 1, CELLS + 1), row = Math.clamp(z, 1, CELLS + 1);
                boolean skirt = column != x || row != z;
                int at = row * ROWS + column, height = heights[at];
                float y = Math.max(height, sea) - (skirt ? Math.max(32.0F, cell / 8.0F) : 0.0F);
                low = Math.min(low, y);
                high = Math.max(high, y);
                int fall = heights[Math.max(0, at - ROWS - 1)] - heights[Math.min(heights.length - 1, at + ROWS + 1)];
                int blockX = (int) (originX + (long) (column - 1) * cell);
                int blockZ = (int) (originZ + (long) (row - 1) * cell);
                var land = shapes.biomes().lookup().at(blockX, Math.max(height, sea) - 1, blockZ);
                boolean frozen = height < sea && land.frozen(blockX, blockZ, sea);
                int slope = fall * 16 / cell;
                int color = color(land, height, sea, frozen, slope);
                points(points, land, height, sea, frozen, slope, waterTile);
                out.putFloat((column - 1) * (float) cell).putFloat(y).putFloat((row - 1) * (float) cell);
                out.put((byte) (color >> 16)).put((byte) (color >> 8)).put((byte) color).put((byte) 255);
            }
        }
        return new Mesh(out.flip(), points.flip(), low, high);
    }

    /**
     * A point for shader packs. They light the land themselves, so only its slope shades it here, and they draw water
     * over its bed: that has a color of its own, and lies as deep as the water is.
     */
    private static void points(ByteBuffer out, TerrainBiomes.Land land, int height, int sea, boolean frozen, int fall,
            int waterTile) {
        int depth = frozen ? 0 : Math.clamp(sea - height, 0, 255);
        int kind = frozen ? TerrainBiomes.SNOW : land.surface(depth);
        int shade = depth > 0 || frozen ? 255 : shade(fall) * 255 / LEVEL_SHADE;
        int color = ground(kind, kind == TerrainBiomes.GRASS ? land.horizon(true) : 0xffffff, Math.min(shade, 280));
        out.putFloat(Math.max(height, sea)).putInt(DistantMaterial.surface(kind) << 24 | color)
            .putInt(depth << 24 | land.water() & 0xffffff).putInt(waterTile);
    }

    /** How bright level land is without a shader pack, of 255. */
    private static final int LEVEL_SHADE = 228;

    private static int shade(int fall) {
        return Math.clamp(LEVEL_SHADE + fall * 3L / 2, 152, 255);
    }

    private static int color(TerrainBiomes.Land land, int height, int sea, boolean frozen, int fall) {
        int depth = sea - height;
        if (depth > 0) {
            if (frozen) return ground(TerrainBiomes.SNOW, 0xffffff, 240);
            // Water over its bed, which darkens with depth.
            int water = Colors.shade(tint(LodModels.mean(Blocks.WATER), land.water()), 256);
            int bed = ground(land.surface(depth), 0xffffff, Math.max(42, 228 - 24 * depth));
            return mix(bed, water, 0.7F);
        }
        int kind = land.surface(depth);
        return ground(kind, kind == TerrainBiomes.GRASS ? land.horizon(true) : 0xffffff, shade(fall));
    }

    private static int ground(int kind, int tint, int shade) {
        int color = tint(LodModels.mean(SurfaceLod.block(kind)), tint);
        return Math.min((color >> 16 & 255) * shade / 255, 255) << 16 | Math.min((color >> 8 & 255) * shade / 255, 255) << 8
            | Math.min((color & 255) * shade / 255, 255);
    }

    private static int tint(int color, int tint) {
        int r = (color >> 16 & 255) * (tint >> 16 & 255) / 255, g = (color >> 8 & 255) * (tint >> 8 & 255) / 255;
        return r << 16 | g << 8 | (color & 255) * (tint & 255) / 255;
    }

    private static int mix(int a, int b, float part) {
        int r = Math.round((a >> 16 & 255) + ((b >> 16 & 255) - (a >> 16 & 255)) * part);
        int g = Math.round((a >> 8 & 255) + ((b >> 8 & 255) - (a >> 8 & 255)) * part);
        return r << 16 | g << 8 | Math.round((a & 255) + ((b & 255) - (a & 255)) * part);
    }

    void draw(RenderPass pass, GpuBufferSlice projection, GpuBufferSlice fog) {
        if (visible.isEmpty() || pipelineFailed) return;
        var pipeline = GamePipelines.compiled(HorizonPipeline.FAR_PIPELINE, pass);
        if (pipeline == null) {
            pipelineFailed = true;
            LoggerFactory.getLogger("Amethyst Renderer").warn("The far terrain pipeline is unavailable");
            return;
        }
        if (indices == null) indices = indices();
        pass.setPipeline(pipeline);
        pass.setUniform("Projection", projection);
        pass.setUniform("Fog", fog);
        pass.setIndexBuffer(indices, IndexType.SHORT);
        for (var tile : visible) {
            pass.setUniform("DynamicTransforms", tile.transform);
            pass.setVertexBuffer(0, tile.buffer.slice());
            pass.drawIndexed((ROWS - 1) * (ROWS - 1) * 6, 1, 0, 0, 0);
        }
    }

    private static GpuBuffer indices() {
        var out = ByteBuffer.allocateDirect((ROWS - 1) * (ROWS - 1) * 6 * Short.BYTES).order(ByteOrder.nativeOrder());
        for (int z = 0; z < ROWS - 1; z++) {
            for (int x = 0; x < ROWS - 1; x++) {
                int a = z * ROWS + x, b = a + ROWS;
                out.putShort((short) a).putShort((short) b).putShort((short) (a + 1));
                out.putShort((short) (a + 1)).putShort((short) b).putShort((short) (b + 1));
            }
        }
        return RenderSystem.getDevice().createBuffer(() -> "Amethyst far terrain indices",
            GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, out.flip());
    }

    void clear() {
        generation++;
        builds = 0;
        results.clear();
        for (var tile : tiles.values()) tile.close();
        tiles.clear();
        shown.clear();
        visible.clear();
        missing.clear();
        pipelineFailed = false;
    }

    @Override
    public void close() {
        clear();
        if (indices != null) indices.close();
        indices = null;
    }
}
