package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.LoggerFactory;

/**
 * Draws voxel terrain at five levels of detail. Units are picked from a quadtree around the camera: a unit is
 * split into four finer ones while the camera is closer than {@link #SPLIT} times its size, so detail falls
 * off smoothly with distance and no two drawn units overlap. Meshes are built on a background thread and kept
 * until their tiles, their overlap with normal terrain or the textures change.
 */
final class VoxelLod implements AutoCloseable {
    private static final float SPLIT = 2.0F;
    /** The same for the coarsest units in the highest detail: those have no trees, only their color on the ground. */
    private static final float TREES_SPLIT = 3.0F;
    private static final int MESH_THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() / 5, 2, 4);
    private static final int MAX_BUILDS = MESH_THREADS * 2 + 1;
    private static final long UPLOAD_BUDGET = 6L << 20;
    private static final long REBUILD_INTERVAL = 1_500_000_000L;
    private static final long FADE_NANOS = 700_000_000L;
    private static final long MAX_TRANSITION_BYTES = 32L << 20;
    /** How long a unit stays on screen for loaded chunks the game has not built, which it may never do. */
    private static final long SETTLE_NANOS = 10_000_000_000L;
    /** Above every level: nothing at all is drawn. */
    private static final int LEVEL_OF_NOTHING = VoxelData.LEVELS + 1;
    /** The coarsest level that may stand in close to the camera. Coarser ones are blocks as big as houses there. */
    private static final int NEAR_STAND_IN = 2;
    /** Rows of chunks inside the render distance that the finest meshes keep, ready for the game to drop them. */
    private static final int KEPT_CHUNKS = 2;
    private static final long KEEP_NANOS = 4_000_000_000L;
    private static final ExecutorService BUILDER = Executors.newFixedThreadPool(MESH_THREADS, runnable ->
        Thread.ofPlatform().name("Amethyst voxel mesher").daemon(true).priority(Thread.MIN_PRIORITY)
            .unstarted(runnable));
    private static final ThreadLocal<LodMesher> MESHERS = ThreadLocal.withInitial(LodMesher::new);
    private static final ThreadLocal<SurfaceLod> SURFACES = ThreadLocal.withInitial(SurfaceLod::new);
    private static final BitSet NOTHING = new BitSet();

    record Key(int level, int x, int z) {
        int size() {
            return VoxelData.UNIT << level;
        }

        Key parent() {
            return new Key(level + 1, Math.floorDiv(x, 2), Math.floorDiv(z, 2));
        }

        /** The unit of a coarser level that this one lies in. */
        Key at(int coarser) {
            return new Key(coarser, x >> coarser - level, z >> coarser - level);
        }
    }

    private record Inputs(int version, int appearance, BitSet hidden, TerrainShapes.Tile shape, int step, int quality, boolean trees) {
        boolean onlyTerrainDiffers(Inputs other) {
            return appearance == other.appearance && hidden.equals(other.hidden);
        }
    }

    private static final class Unit {
        final Key key;
        final SurfaceLod.Grid surface = new SurfaceLod.Grid();
        Inputs target;
        Inputs built;
        boolean building;
        long nextRebuild;
        long lastWanted;
        /** For the finest level: the chunks the game draws this frame, one bit each in row order. */
        long handedOver;
        /** Those of them whose sea floor the game draws too: only there distant ground makes way. */
        long groundHandedOver;
        long groundHandedOverSet;
        /** The value {@link #parameters} holds. */
        long handedOverSet;
        /** When a unit of another level started to replace this one. */
        long left;
        double urgency;
        double distance;
        GpuBuffer buffer;
        int[] starts;
        MeshCells cells;
        /** The solid faces to draw this frame: a first face and a count each. */
        int[] ranges;
        int rangeCount;
        /** What the ranges depend on, as they were chosen: they stay until any of it changes. */
        MeshCells rangesOf;
        long rangesShown;
        int rangesFaces;
        int rangesColumn;
        int rangesRow;
        int rangesHeight;
        /** The squares nearer ground hides, according to {@link #behindOf}. */
        long behind;
        Outlook behindOf;
        int minY;
        int maxY;
        Skyline.Relief relief;
        int faces;
        long appeared;
        Unit outgoing;
        Matrix4f parameters;
        float fade;
        float far;
        GpuBufferSlice transform;
        /** The sides with no finer unit next to them, whose edge faces are hidden: 1 -z, 2 +z, 4 -x, 8 +x. */
        int hiddenEdges;
        /** Where the unit sits relative to the camera this frame, for transforms written again later. */
        final Vector3f offset = new Vector3f();

        Unit(Key key) {
            this.key = key;
        }

        int quads() {
            return starts == null ? 0 : starts[7];
        }
    }

    private record Result(int generation, Unit unit, Inputs inputs, LodMesher.Mesh mesh, MeshCells cells, Skyline.Relief relief) {}

    private final HashMap<Key, Unit> units = new HashMap<>();
    private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
    private final ArrayList<Unit> leaves = new ArrayList<>();
    private final ArrayDeque<Unit> pending = new ArrayDeque<>();
    private final ArrayList<Unit> drawn = new ArrayList<>();
    /** The units the camera's distance asks for, everything above them, and what is drawn instead for now. */
    private final HashSet<Key> chosen = new HashSet<>();
    private final HashSet<Key> inner = new HashSet<>();
    private final HashSet<Key> shownKeys = new HashSet<>();
    /** Chosen units with tiles still on their way from a server, which sent a coarser view of them. */
    private final HashSet<Key> awaiting = new HashSet<>();
    /** Units fading out under those of another level. */
    private final ArrayList<Unit> leaving = new ArrayList<>();
    private double centerX;
    private double centerZ;
    /** Since when all chunks of a unit inside the render distance have been loaded. */
    private HashMap<Key, Long> settling = new HashMap<>();
    private final ArrayList<Unit> visible = new ArrayList<>();
    private final ArrayList<GpuBuffer> spare = new ArrayList<>();
    private int generation;
    private int builds;
    private long transitionBytes;
    private ByteBuffer staging;
    private GpuTextureView atlas;
    private boolean pipelineFailed;
    private int debugQuads;
    private int hiddenUnits;

    int unitCount() {
        return units.size();
    }

    int drawnCount() {
        return visible.size();
    }

    int quadCount() {
        return debugQuads;
    }

    boolean building() {
        return builds > 0;
    }

    /** The parts of a plan still to do. Done in one go, a plan was the longest frame of every tenth of a second. */
    private final ArrayDeque<Runnable> planning = new ArrayDeque<>();

    boolean planning() {
        return !planning.isEmpty();
    }

    /** Goes on with the plan, for {@code nanos} or one part of it. */
    void continuePlan(long nanos) {
        long end = System.nanoTime() + nanos;
        while (!planning.isEmpty()) {
            planning.poll().run();
            if (System.nanoTime() >= end) return;
        }
    }

    /**
     * Chooses the units to draw and queues the outdated ones, the most visible first, in parts that
     * {@link #continuePlan} runs.
     */
    void plan(VoxelStore store, HorizonRenderer.LoadedChunks present, HorizonRenderer.LoadedChunks loaded,
            double cameraX, double cameraZ, int near,
            int far, long now, LodMesher.BiomeLookup biomes, TerrainShapes shapes,
            HorizonView view, double cameraY) {
        var settledBefore = settling;
        settling = new HashMap<>();
        int top = VoxelData.LEVELS - 1;
        int rootSize = VoxelData.UNIT << top;
        double reach = far * 16.0;
        int centerChunkX = (int) Math.floor(cameraX) >> 4;
        int centerChunkZ = (int) Math.floor(cameraZ) >> 4;
        var wanted = new ArrayList<Key>();
        for (int z = (int) Math.floor((cameraZ - reach) / rootSize); z <= (int) Math.floor((cameraZ + reach) / rootSize); z++) {
            for (int x = (int) Math.floor((cameraX - reach) / rootSize); x <= (int) Math.floor((cameraX + reach) / rootSize); x++) {
                select(new Key(top, x, z), cameraX, cameraZ, reach, near, present, loaded, settledBefore, now,
                    wanted);
            }
        }
        planning.clear();
        planning.add(() -> planUnits(wanted, store, present, loaded, cameraX, cameraZ, near, reach, now, biomes, shapes,
            view, cameraY, centerChunkX, centerChunkZ));
    }

    private void planUnits(ArrayList<Key> wanted, VoxelStore store, HorizonRenderer.LoadedChunks present,
            HorizonRenderer.LoadedChunks loaded, double cameraX, double cameraZ, int near, double reach, long now,
            LodMesher.BiomeLookup biomes, TerrainShapes shapes, HorizonView view, double cameraY, int centerChunkX,
            int centerChunkZ) {
        int top = VoxelData.LEVELS - 1;
        leaves.clear();
        centerX = cameraX;
        centerZ = cameraZ;
        int appearance = LodModels.generation();
        int detail = GraphicsProfiles.surfaceDetail();
        Function<Key, Unit> aim = key -> {
            int version = store.unitVersion(key.level, key.x, key.z);
            int side = key.size() >> 4;
            var shape = shapes == null ? null : shapes.tile(key.x * side, key.z * side);
            if (version == 0 && shape == null) {
                return null;
            }
            var unit = units.computeIfAbsent(key, Unit::new);
            unit.distance = distance(key, cameraX, cameraZ);
            unit.lastWanted = now;
            boolean nearTerrain = unit.distance < (near + 2) * 16.0;
            // The outermost chunks stay in the finest meshes, where handOver hides them while the game draws them.
            // Left out, each row the game dropped behind the player was missing until the mesh had been rebuilt:
            // a strip that flickered for 0.1 to 0.2 seconds at every chunk border crossed.
            int inner = key.level == 0 ? Math.max(0, near - KEPT_CHUNKS) : near;
            var mask = nearTerrain ? hidden(key, loaded, centerChunkX, centerChunkZ, inner) : NOTHING;
            int step = shape == null ? 1 : ShapeMesher.step(key.level, unit.distance, detail);
            unit.target = new Inputs(version, appearance, mask, shape, step, shape == null ? 0 : detail,
                shape != null && detail != 0 && GraphicsProfiles.distantTrees());
            unit.far = (float) reach;
            return unit;
        };
        awaiting.clear();
        for (var key : wanted) {
            if (store.awaits(key.level, key.x, key.z)) awaiting.add(key);
            var unit = aim.apply(key);
            if (unit != null) leaves.add(unit);
        }
        var requested = new HashSet<Key>();
        gameDraws = loaded;
        gameReach = (near + 2) * 16.0;
        chooseDrawn(now, requested);
        // Stand-ins on screen follow the chunks the game draws, as the chosen units do.
        for (var unit : drawn) {
            if (!chosen.contains(unit.key)) requested.add(unit.key);
        }
        orderDrawn();
        planning.add(() -> planBuilds(aim, requested, store, now, biomes, view, cameraX, cameraY, cameraZ));
    }

    private void planBuilds(Function<Key, Unit> aim, HashSet<Key> requested, VoxelStore store, long now,
            LodMesher.BiomeLookup biomes, HorizonView view, double cameraX, double cameraY, double cameraZ) {
        int top = VoxelData.LEVELS - 1;
        var ready = new ArrayList<Unit>();
        var first = new HashSet<Key>();
        for (var key : requested) {
            var unit = aim.apply(key);
            if (unit == null) continue;
            if (unit.built == null) first.add(key);
            if (isReady(unit, now)) ready.add(unit);
        }
        for (var leaf : leaves) {
            // Finished before the rough view of its area it would be drawn among gaps, then give way to that view.
            boolean waits = false;
            for (var key = leaf.key; leaf.built == null && !waits && key.level < top; ) {
                key = key.parent();
                waits = first.contains(key);
            }
            if (!waits && isReady(leaf, now)) ready.add(leaf);
        }
        var iterator = units.values().iterator();
        while (iterator.hasNext()) {
            var unit = iterator.next();
            if (now - unit.lastWanted > KEEP_NANOS) {
                release(unit);
                unit.target = null;
                iterator.remove();
            }
        }
        // Units whose real-chunk mask changed and new units take turns; refreshed terrain waits.
        // A mask change waiting behind every new unit within 512 blocks left distant terrain drawn under chunks the
        // game had started drawing, as a dark band along the edge of the loaded area. Going before all new units,
        // the stream of mask changes while flying kept new units from ever being built: the far terrain ahead
        // stayed missing, leaving a flat edge on the horizon.
        var masks = new ArrayList<Unit>();
        var fresh = new ArrayList<Unit>();
        var refresh = new ArrayList<Unit>();
        for (var unit : ready) {
            (unit.buffer == null || unit.built == null ? fresh
                : !unit.built.hidden.equals(unit.target.hidden) ? masks : refresh).add(unit);
        }
        Comparator<Unit> nearest = Comparator.comparingDouble(unit -> unit.distance);
        masks.sort(nearest);
        for (var unit : fresh) {
            unit.urgency = urgency(unit, top, view, cameraX, cameraY, cameraZ, store.minY,
                store.minY + store.worldHeight);
        }
        fresh.sort(Comparator.comparingDouble(unit -> -unit.urgency));
        refresh.sort(nearest);
        pending.clear();
        for (int i = 0; i < Math.max(masks.size(), fresh.size()); i++) {
            if (i < masks.size()) pending.add(masks.get(i));
            if (i < fresh.size()) pending.add(fresh.get(i));
        }
        pending.addAll(refresh);
        startBuilds(store, now, biomes);
    }

    /**
     * How soon a new unit should be built. The rough views of whole areas come first, as they are quick and close
     * every gap. The rest goes by how coarse the terrain now on screen there looks from the camera, in view first.
     */
    private double urgency(Unit unit, int top, HorizonView view, double cameraX, double cameraY, double cameraZ,
            int minY, int maxY) {
        var key = unit.key;
        int shown = LEVEL_OF_NOTHING;
        for (var at = key; at.level <= top; at = at.parent()) {
            if (shownKeys.contains(at)) {
                shown = at.level;
                break;
            }
        }
        double urgency = (1 << shown) / Math.max(64.0, unit.distance);
        if (!chosen.contains(key)) urgency *= key.level == top ? 1000.0 : 2.0;
        double x = (double) key.x * key.size() - cameraX;
        double z = (double) key.z * key.size() - cameraZ;
        return view.isVisible(x, minY - cameraY, z, x + key.size(), maxY - cameraY, z + key.size())
            ? urgency * 4.0 : urgency;
    }

    private void select(Key key, double cameraX, double cameraZ, double reach, int near,
            HorizonRenderer.LoadedChunks present, HorizonRenderer.LoadedChunks loaded, HashMap<Key, Long> settledBefore,
            long now, ArrayList<Key> out) {
        int size = key.size();
        double minX = (double) key.x * size;
        double minZ = (double) key.z * size;
        double dx = Math.max(0.0, Math.max(minX - cameraX, cameraX - (minX + size)));
        double dz = Math.max(0.0, Math.max(minZ - cameraZ, cameraZ - (minZ + size)));
        if (dx * dx + dz * dz > reach * reach) {
            return;
        }
        // Only the finest units can hide single chunks at once, so they always reach past the render distance. At 32
        // chunks the edge fell into coarser ones, which waited for a new mesh at every chunk border crossed.
        double nearest = Math.sqrt(dx * dx + dz * dz);
        int detail = GraphicsProfiles.surfaceDetail();
        if (key.level > 0 && (nearest < split(key.level, detail) * size || nearest < (near + 2) * 16.0)) {
            for (int i = 0; i < 4; i++) {
                select(new Key(key.level - 1, key.x * 2 + (i & 1), key.z * 2 + (i >> 1)), cameraX, cameraZ, reach,
                    near, present, loaded, settledBefore, now, out);
            }
            return;
        }
        // Skip units that normal terrain covers completely: inside the render distance and every chunk loaded.
        // Skipping by distance alone dropped distant terrain ahead of the player before the real chunks arrived,
        // leaving open sky until they did. Loaded, not built: the game builds only sections that have been in view,
        // so about half the chunks around the player have none. Kept for those, distant terrain showed over the
        // real ground for a moment whenever they came into view and the game built them.
        double farX = Math.max(Math.abs(minX - cameraX), Math.abs(minX + size - cameraX));
        double farZ = Math.max(Math.abs(minZ - cameraZ), Math.abs(minZ + size - cameraZ));
        if (Math.sqrt(farX * farX + farZ * farZ) < (near - 1) * 16.0 && allLoaded(key, present)) {
            // One already on screen stays a while longer for the chunks the game has yet to build. Dropped as soon
            // as they were loaded, it left the newest row of chunks undrawn until the game had built it: a dark
            // strip on the sea, along the front of the real terrain, while flying. The same goes for one not on screen
            // yet: after joining a world or teleporting, whole mountains were missing until the game had built them.
            long since = settledBefore.getOrDefault(key, now);
            settling.put(key, since);
            if (now - since >= SETTLE_NANOS || allLoaded(key, loaded)) {
                return;
            }
        }
        out.add(key);
    }

    /** How many times its size a unit may be away from the camera and still be split. */
    static float split(int level, int detail) {
        return level == VoxelData.LEVELS - 1 && detail == 2 ? TREES_SPLIT : SPLIT;
    }

    private static boolean allLoaded(Key key, HorizonRenderer.LoadedChunks loaded) {
        int chunks = key.size() >> 4;
        int firstX = key.x * chunks;
        int firstZ = key.z * chunks;
        for (int z = 0; z < chunks; z++) {
            for (int x = 0; x < chunks; x++) {
                if (!loaded.has(firstX + x, firstZ + z)) return false;
            }
        }
        return true;
    }

    static double distance(Key key, double cameraX, double cameraZ) {
        int size = key.size();
        double minX = (double) key.x * size;
        double minZ = (double) key.z * size;
        double dx = Math.max(0.0, Math.max(minX - cameraX, cameraX - (minX + size)));
        double dz = Math.max(0.0, Math.max(minZ - cameraZ, cameraZ - (minZ + size)));
        return Math.sqrt(dx * dx + dz * dz);
    }

    /** Chunks that normal terrain draws, as in {@link HorizonRenderer#hidden}. */
    private static BitSet hidden(Key key, HorizonRenderer.LoadedChunks loaded, int centerX, int centerZ, int near) {
        int chunks = key.size() >> 4;
        var result = new BitSet(chunks * chunks);
        int firstX = key.x * chunks;
        int firstZ = key.z * chunks;
        // Coarse units span far more chunks than the render distance.
        int reach = near + 2;
        for (int z = Math.max(0, centerZ - reach - firstZ); z < Math.min(chunks, centerZ + reach + 1 - firstZ); z++) {
            for (int x = Math.max(0, centerX - reach - firstX); x < Math.min(chunks, centerX + reach + 1 - firstX); x++) {
                if (ChunkTrackingView.isWithinDistance(centerX, centerZ, near, firstX + x, firstZ + z, false)
                        && loaded.has(firstX + x, firstZ + z)) {
                    result.set(z * chunks + x);
                }
            }
        }
        return result;
    }

    /** The chunks the game draws, for the plan being made, and how far they may reach. */
    private HorizonRenderer.LoadedChunks gameDraws;
    private double gameReach;

    /**
     * Picks the units on screen: the chosen ones where they are built, and a coarser or finer one standing in where
     * they are not. The level before a split or merge stays until its replacement is complete, so crossing a detail
     * boundary cannot open a hole to the sky. Adds the stand-ins worth building to {@code requested}.
     */
    private void chooseDrawn(long now, HashSet<Key> requested) {
        var previous = new HashMap<Key, Unit>();
        for (var unit : drawn) {
            if (unit.buffer != null) previous.put(unit.key, unit);
        }
        chosen.clear();
        inner.clear();
        var roots = new HashSet<Key>();
        for (var leaf : leaves) chosen.add(leaf.key);
        var areas = new HashSet<>(chosen);
        areas.addAll(awaiting);
        for (var area : areas) {
            var key = area;
            while (key.level < VoxelData.LEVELS - 1) {
                key = key.parent();
                if (!inner.add(key)) break;
            }
            roots.add(area.at(VoxelData.LEVELS - 1));
        }
        drawn.clear();
        for (var root : roots) cover(root, now, previous, drawn, requested);
        shownKeys.clear();
        for (var unit : drawn) shownKeys.add(unit.key);
        startFades(now, previous);
    }

    /** Adds the units that draw an area; returns whether they leave no gap in it. */
    private boolean cover(Key key, long now, HashMap<Key, Unit> previous, ArrayList<Unit> out, HashSet<Key> requested) {
        var unit = units.get(key);
        if (!inner.contains(key)) {
            if (awaiting.contains(key)) {
                if (unit != null && unit.buffer != null) out.add(unit);
                return false;
            }
            if (!chosen.contains(key)) return true;
            if (unit.built != null) {
                if (unit.buffer != null) out.add(unit);
                return true;
            }
            // During a merge, the finer units stay while their replacement is built.
            int before = out.size();
            addBelow(key, now, previous, out);
            // Chosen again as the player moves off, the game still draws all of it. Counted as a gap, the finished units
            // around it gave way to a coarse one for a moment, whose mesh leaves out the chunks near the player: a strip
            // of land along the edge of the real terrain vanished and faded back in.
            return out.size() > before || distance(key, centerX, centerZ) < gameReach && allLoaded(key, gameDraws);
        }
        int before = out.size();
        boolean complete = true;
        for (int i = 0; i < 4; i++) {
            complete &= cover(new Key(key.level - 1, key.x * 2 + (i & 1), key.z * 2 + (i >> 1)), now, previous, out,
                requested);
        }
        if (complete) return true;
        boolean fits = key.level <= NEAR_STAND_IN || previous.containsKey(key)
            || distance(key, centerX, centerZ) >= key.size() / 2.0;
        if (fits && !previous.containsKey(key) && distance(key, centerX, centerZ) < gameReach) {
            // Next to the real terrain, finer units on screen stay as well, for the same reason.
            for (int i = before; i < out.size(); i++) if (previous.containsKey(out.get(i).key)) return false;
        }
        if (fits && unit != null && unit.built != null && unit.buffer != null) {
            out.subList(before, out.size()).clear();
            unit.lastWanted = now;
            out.add(unit);
            return true;
        }
        // Every second level is enough: each step then replaces one unit by at most sixteen.
        if (fits && (VoxelData.LEVELS - 1 - key.level) % 2 == 0) requested.add(key);
        return false;
    }

    private static void addBelow(Key key, long now, HashMap<Key, Unit> previous, ArrayList<Unit> out) {
        if (key.level == 0) return;
        for (int i = 0; i < 4; i++) {
            var child = new Key(key.level - 1, key.x * 2 + (i & 1), key.z * 2 + (i >> 1));
            var unit = previous.get(child);
            if (unit != null) {
                unit.lastWanted = now;
                out.add(unit);
            } else {
                addBelow(child, now, previous, out);
            }
        }
    }

    /**
     * Dithers units of another level into the ones they replace, both changing at once so that together they always
     * cover every pixel. Where the old ones are still fading in, the new ones go on from there instead.
     */
    private void startFades(long now, HashMap<Key, Unit> previous) {
        leaving.removeIf(unit -> shownKeys.contains(unit.key) || unit.buffer == null || now - unit.left >= FADE_NANOS);
        var replaced = new HashMap<Key, ArrayList<Unit>>();
        for (var old : previous.values()) {
            if (shownKeys.contains(old.key)) continue;
            for (var key = old.key; key.level < VoxelData.LEVELS - 1; ) {
                key = key.parent();
                if (shownKeys.contains(key)) {
                    replaced.computeIfAbsent(key, ignored -> new ArrayList<>()).add(old);
                    break;
                }
            }
        }
        for (var unit : drawn) {
            if (previous.containsKey(unit.key)) continue;
            var old = replaced.getOrDefault(unit.key, new ArrayList<>());
            for (var key = unit.key; old.isEmpty() && key.level < VoxelData.LEVELS - 1; ) {
                key = key.parent();
                if (previous.containsKey(key)) old.add(previous.get(key));
            }
            long oldest = now;
            boolean settled = true;
            for (var one : old) {
                oldest = Math.min(oldest, one.appeared);
                settled &= now - one.appeared >= FADE_NANOS;
            }
            finishTransition(unit);
            unit.appeared = settled ? now : oldest;
            if (!settled) continue;
            for (var one : old) {
                if (leaving.contains(one)) continue;
                finishTransition(one);
                one.left = now;
                leaving.add(one);
            }
        }
    }

    private boolean isReady(Unit unit, long now) {
        return unit.target != null && !unit.building && !unit.target.equals(unit.built)
            && (unit.built == null || !unit.target.onlyTerrainDiffers(unit.built) || now - unit.nextRebuild >= 0);
    }

    private void startBuilds(VoxelStore store, long now, LodMesher.BiomeLookup biomes) {
        while (builds < MAX_BUILDS && !pending.isEmpty()) {
            var unit = pending.removeFirst();
            var inputs = unit.target;
            int owner = generation;
            unit.building = true;
            unit.nextRebuild = now + REBUILD_INTERVAL;
            builds++;
            BUILDER.execute(() -> {
                LodMesher.Mesh mesh = null;
                MeshCells cells = null;
                Skyline.Relief relief = null;
                try {
                    var key = unit.key;
                    var mask = inputs.shape == null ? null : (BitSet) inputs.hidden.clone();
                    mesh = inputs.version == 0 ? LodMesher.empty()
                        : MESHERS.get().build(store, key.level, key.x, key.z, inputs.hidden, biomes, mask);
                    var ground = mesh.ground();
                    if (inputs.shape != null) {
                        int chunks = key.size() >> 4;
                        if (mask.nextClearBit(0) < chunks * chunks) {
                            if (inputs.step < 0) {
                                var mesher = SURFACES.get();
                                mesher.textures();
                                mesh = mesher.add(unit.surface, inputs.shape, key, mask, mesh, store.minY,
                                    -inputs.step, inputs.quality, inputs.trees);
                            } else {
                                mesh = new ShapeMesher(store.minY).add(inputs.shape, key, inputs.step, mask, mesh,
                                    inputs.quality, inputs.trees);
                            }
                        }
                    }
                    relief = Skyline.relief(mesh, ground, inputs.hidden, inputs.shape != null, key.level, store.minY);
                    cells = new MeshCells(mesh, key.level);
                } catch (RuntimeException exception) {
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Could not build voxel terrain {}", unit.key,
                        exception);
                } finally {
                    results.add(new Result(owner, unit, inputs, mesh, cells, relief));
                }
            });
        }
    }

    /** Uploads finished meshes, a few megabytes per frame at most. */
    void upload(VoxelIngest ingest, long now) {
        LodModels.upload();
        long budget = UPLOAD_BUDGET;
        Result result;
        while (budget > 0 && (result = results.poll()) != null) {
            if (result.generation != generation) {
                continue;
            }
            builds--;
            var unit = result.unit;
            unit.building = false;
            if (unit.target == null) {
                continue;
            }
            var before = unit.built;
            unit.built = result.inputs;
            if (result.cells == null) continue;
            var mesh = result.mesh;
            boolean first = unit.buffer == null;
            // Keep the old surface while new details arrive. Never retain a mask covering normal chunks.
            if (!first && mesh.count() > 0 && before.onlyTerrainDiffers(result.inputs)
                    && now - unit.appeared >= FADE_NANOS
                    && transitionBytes + unit.buffer.size() <= MAX_TRANSITION_BYTES) {
                finishTransition(unit);
                var old = new Unit(unit.key);
                old.built = before;
                old.buffer = unit.buffer;
                old.starts = unit.starts;
                old.cells = unit.cells;
                old.minY = unit.minY;
                old.maxY = unit.maxY;
                transitionBytes += old.buffer.size();
                unit.outgoing = old;
                unit.appeared = now;
            } else {
                if (unit.outgoing != null) unit.appeared = now - FADE_NANOS;
                release(unit);
            }
            if (mesh.count() == 0) {
                    continue;
            }
            var quads = result.cells.takeQuads();
            int bytes = quads.length * Integer.BYTES;
            if (staging == null || staging.capacity() < bytes) {
                staging = ByteBuffer.allocateDirect(Math.max(bytes, 1 << 20)).order(ByteOrder.nativeOrder());
            }
            staging.clear();
            staging.asIntBuffer().put(quads);
            staging.limit(bytes);
            if (first) unit.appeared = now;
            unit.buffer = takeBuffer(bytes);
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(unit.buffer.slice(0L, bytes), staging);
            unit.starts = mesh.starts();
            unit.cells = result.cells;
            unit.minY = mesh.minY();
            unit.maxY = mesh.maxY();
            unit.relief = result.relief;
            if (outlook != null) outlook.hidden.remove(unit);
            unit.behind = 0;
            budget -= bytes;
        }
        // Refill immediately. Waiting for the next plan would cap uploads at 50 units/second.
        if (builds < MAX_BUILDS && !pending.isEmpty()) startBuilds(ingest.store, now, ingest);
    }

    private GpuBuffer takeBuffer(int bytes) {
        long capacity = HorizonRenderer.bufferSize(bytes);
        for (int i = spare.size() - 1; i >= 0; i--) {
            if (spare.get(i).size() == capacity) {
                return spare.remove(i);
            }
        }
        return TexelViews.keep(RenderSystem.getDevice().createBuffer(() -> "Amethyst voxel terrain",
            GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, capacity));
    }

    private void finishTransition(Unit unit) {
        if (unit.outgoing != null) {
            transitionBytes -= unit.outgoing.buffer.size();
            release(unit.outgoing);
            unit.outgoing = null;
        }
    }

    private void release(Unit unit) {
        finishTransition(unit);
        if (unit.buffer != null) {
            if (spare.size() < 64) {
                spare.add(unit.buffer);
            } else {
                TexelViews.close(unit.buffer);
            }
            unit.buffer = null;
        }
        unit.starts = null;
        unit.cells = null;
    }

    /** Returns whether every chunk just outside normal terrain is known and drawn. */
    boolean covers(VoxelStore store, int centerX, int centerZ, int near) {
        int reach = near + 1;
        for (int z = -reach; z <= reach; z++) {
            for (int x = -reach; x <= reach; x++) {
                if (ChunkTrackingView.isWithinDistance(centerX, centerZ, near + 1, centerX + x, centerZ + z, false)
                        && !ChunkTrackingView.isWithinDistance(centerX, centerZ, near, centerX + x, centerZ + z, false)
                        && !store.knows(centerX + x, centerZ + z)) {
                    if (!shapeCovers(centerX + x, centerZ + z)) return false;
                }
            }
        }
        for (var leaf : leaves) {
            // A leaf still building is covered while a coarser or finer mesh it replaces is drawn over its area.
            if (leaf.distance < (near + 1) * 16.0 && leaf.built == null && !drawnOver(leaf.key)) {
                return false;
            }
        }
        return !leaves.isEmpty();
    }

    private boolean drawnOver(Key key) {
        long minX = (long) key.x * key.size();
        long minZ = (long) key.z * key.size();
        for (var unit : drawn) {
            if (unit.buffer == null) continue;
            long size = unit.key.size();
            long x = unit.key.x * size;
            long z = unit.key.z * size;
            if (x < minX + key.size() && minX < x + size && z < minZ + key.size() && minZ < z + size) return true;
        }
        return false;
    }

    private boolean shapeCovers(int x, int z) {
        for (var unit : drawn) {
            int side = unit.key.size() >> 4;
            if (unit.buffer != null && unit.built.shape != null
                    && Math.floorDiv(x, side) == unit.key.x && Math.floorDiv(z, side) == unit.key.z) return true;
        }
        return false;
    }

    /** The level of the finest drawn unit next to a unit's side, or a large number when none is drawn there. */
    private static int levelAt(LongOpenHashSet[] present, Key key, int dx, int dz) {
        int size = VoxelData.UNIT << key.level();
        long x = (long) key.x() * size + (dx > 0 ? size : dx < 0 ? -1 : 0);
        long z = (long) key.z() * size + (dz > 0 ? size : dz < 0 ? -1 : 0);
        for (int level = 0; level < key.level; level++) {
            int s = VoxelData.UNIT << level;
            if (present[level].contains(ChunkPos.pack((int) Math.floorDiv(x, s), (int) Math.floorDiv(z, s)))) {
                return level;
            }
        }
        return Integer.MAX_VALUE;
    }

    // Only the chosen neighbors affect edge masks and ordering, so compute them at plan time.
    private void orderDrawn() {
        var present = new LongOpenHashSet[VoxelData.LEVELS];
        for (int level = 0; level < present.length; level++) present[level] = new LongOpenHashSet();
        for (var unit : drawn) present[unit.key.level].add(ChunkPos.pack(unit.key.x, unit.key.z));
        for (var unit : drawn) {
            var key = unit.key;
            unit.hiddenEdges = (levelAt(present, key, 0, -1) < key.level() ? 0 : 1)
                | (levelAt(present, key, 0, 1) < key.level() ? 0 : 2)
                | (levelAt(present, key, -1, 0) < key.level() ? 0 : 4)
                | (levelAt(present, key, 1, 0) < key.level() ? 0 : 8);
        }
        drawn.sort(Comparator.comparingDouble(unit -> unit.distance));
    }

    static float fade(long elapsed) {
        float t = Math.clamp((float) elapsed / FADE_NANOS, 0.0F, 1.0F);
        return t * t * (3.0F - 2.0F * t);
    }

    private static Matrix4f parameters(Unit unit) {
        var p = unit.parameters;
        float textures = textured(unit.key.level, GraphicsProfiles.surfaceDetail()) ? 1.0F : 0.0F;
        if (p == null || p.m01() != unit.hiddenEdges || p.m02() != unit.fade || p.m03() != unit.far
                || p.m10() != textures || unit.handedOver != unit.handedOverSet
                || unit.groundHandedOver != unit.groundHandedOverSet) {
            unit.groundHandedOverSet = unit.groundHandedOver;
            long ground = unit.groundHandedOver;
            unit.handedOverSet = unit.handedOver;
            long bits = unit.handedOver;
            unit.parameters = new Matrix4f().m00(1 << unit.key.level).m01(unit.hiddenEdges)
                .m02(unit.fade).m03(unit.far).m10(textures)
                .m20(bits & 0xffff).m21(bits >>> 16 & 0xffff).m22(bits >>> 32 & 0xffff).m23(bits >>> 48)
                .m30(ground & 0xffff).m31(ground >>> 16 & 0xffff).m32(ground >>> 32 & 0xffff).m33(ground >>> 48);
        }
        return unit.parameters;
    }

    // One uniform decision per LOD band, shared by saved chunks, generated surfaces and pack redraws.
    static boolean textured(int level, int quality) {
        return level < quality;
    }

    /** Culls drawn units against the view and writes their transforms. */
    void prepareDraw(HorizonView view, double cameraX, double cameraY, double cameraZ, Matrix4fc rotation,
            Vector4f light, int minY) {
        visible.clear();
        GamePipelines.reserveQuads(INDEX_QUADS * 6);
        debugQuads = 0;
        hiddenUnits = 0;
        var view0 = GameTextures.blocks();
        if (atlas != view0) {
            if (atlas != null) {
                LodModels.reset();
            }
            atlas = view0;
        }
        long now = System.nanoTime();
        lookOut(now, cameraX, cameraY, cameraZ);
        drawRotation = new Matrix4f(rotation);
        drawLight = light;
        for (var unit : drawn) {
            show(unit, fade(now - unit.appeared), now, view, cameraX, cameraY, cameraZ, minY);
        }
        for (var unit : leaving) {
            long elapsed = now - unit.left;
            if (elapsed < FADE_NANOS) {
                show(unit, -1.0F - fade(elapsed), now, view, cameraX, cameraY, cameraZ, minY);
            }
        }
        refreshTransforms();
    }

    private static final ExecutorService LOOKOUT = Executors.newSingleThreadExecutor(runnable ->
        Thread.ofPlatform().name("Amethyst skyline").daemon(true).unstarted(runnable));
    /** The units nearer ground hides from everywhere within {@code reach} of a point, by the {@link MeshCells} it hides. */
    private record Outlook(int generation, double x, double y, double z, double reach,
            HashMap<Unit, Long> hidden) {
        boolean holds(double toX, double toY, double toZ) {
            double dx = toX - x, dy = toY - y, dz = toZ - z;
            return dx * dx + dy * dy + dz * dz <= reach * reach;
        }
    }

    private Outlook outlook;
    private boolean lookingOut;
    /** Whether {@link #outlook} holds for the camera of this frame. */
    private boolean outlookHolds;
    private long lookedOut;
    private double lastX;
    private double lastY;
    private double lastZ;
    private long lastMoved;
    private double velocityX;
    private double velocityY;
    private double velocityZ;

    /**
     * Keeps {@link #outlook} up to date on a thread of its own, for a stretch around where the camera is headed. Faster
     * than that, or after a teleport, everything is drawn until the next one is ready.
     */
    private void lookOut(long now, double x, double y, double z) {
        Optional<Outlook> finished;
        while ((finished = outlooks.poll()) != null) {
            lookingOut = false;
            outlook = finished.orElse(null);
        }
        double seconds = (now - lastMoved) / 1.0e9;
        if (seconds > 0.02) {
            // Smoothed over a few frames; the camera of a jump or a teleport is not headed anywhere.
            double keep = seconds > 0.2 ? 0.0 : 0.5;
            velocityX = velocityX * keep + (x - lastX) / seconds * (1.0 - keep);
            velocityY = velocityY * keep + (y - lastY) / seconds * (1.0 - keep);
            velocityZ = velocityZ * keep + (z - lastZ) / seconds * (1.0 - keep);
            lastX = x;
            lastY = y;
            lastZ = z;
            lastMoved = now;
        }
        var known = outlook;
        if (known != null && known.generation != generation) known = null;
        outlookHolds = known != null && known.holds(x, y, z);
        if (lookingOut || drawn.isEmpty()) return;
        boolean aside = known == null || !new Outlook(0, known.x, known.y, known.z, known.reach * 0.4, null).holds(x, y, z);
        // From high above nothing is hidden, and finding that out takes longest.
        boolean useful = known == null || known.hidden.size() * 20 > drawn.size();
        if (now - lookedOut < (aside && useful ? 0L : 250_000_000L)) return;
        double speed = Math.sqrt(velocityX * velocityX + velocityY * velocityY + velocityZ * velocityZ);
        double ahead = Math.min(0.03, 3.0 / Math.max(1.0, speed));
        double reach = Math.min(4.0, 0.3 + speed * 0.04);
        double atX = x + velocityX * ahead, atY = y + velocityY * ahead, atZ = z + velocityZ * ahead;
        var entries = new ArrayList<Skyline.Entry>(drawn.size());
        var byKey = new HashMap<Key, Unit>(drawn.size() * 2);
        for (var unit : drawn) {
            if (unit.buffer == null) continue;
            // Units fading in or out let the ones behind them through.
            boolean whole = now - unit.appeared >= FADE_NANOS && unit.outgoing == null;
            entries.add(new Skyline.Entry(unit.key, unit.relief, unit.maxY, whole));
            if (unit.outgoing == null) byKey.put(unit.key, unit);
        }
        int owner = generation;
        lookingOut = true;
        lookedOut = now;
        LOOKOUT.execute(() -> {
            Outlook found = null;
            try {
                // A little more than promised, for the view that sways as the player walks.
                skyline.begin(atX, atY, atZ, reach + 0.15);
                var hidden = new HashMap<Unit, Long>();
                skyline.hidden(entries).forEach((key, squares) -> {
                    var unit = byKey.get(key);
                    if (unit != null) hidden.put(unit, squares);
                });
                found = new Outlook(owner, atX, atY, atZ, reach, hidden);
            } catch (RuntimeException exception) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Could not tell which terrain is hidden", exception);
            } finally {
                outlooks.add(Optional.ofNullable(found));
            }
        });
    }

    private final ConcurrentLinkedQueue<Optional<Outlook>> outlooks = new ConcurrentLinkedQueue<>();
    private final Skyline skyline = new Skyline();

    /** Finds the chunks of the finest units in view that the game draws by now; their meshes follow later. */
    void handOver(HorizonRenderer.LoadedChunks loaded, HorizonView view, double cameraX, double cameraY,
            double cameraZ, int near) {
        int centerChunkX = (int) Math.floor(cameraX) >> 4;
        int centerChunkZ = (int) Math.floor(cameraZ) >> 4;
        for (int list = 0; list < 2; list++) {
            for (var unit : list == 0 ? drawn : leaving) {
                var key = unit.key;
                if (key.level != 0 || unit.buffer == null) continue;
                // Left as they were, the bits of a unit the player had moved away from kept hiding its last row of
                // chunks: a hole to the sky that stayed. The game draws up to a chunk past the render distance.
                if (distance(key, cameraX, cameraZ) > (near + 2) * 16.0) {
                    unit.handedOver = 0;
                    unit.groundHandedOver = 0;
                    continue;
                }
                double x = (double) key.x * key.size() - cameraX;
                double z = (double) key.z * key.size() - cameraZ;
                if (!view.isVisible(x, unit.minY - cameraY, z, x + key.size(), unit.maxY - cameraY, z + key.size())) {
                    continue;
                }
                unit.handedOver = 0;
                var chunks = hidden(key, loaded, centerChunkX, centerChunkZ, near).toLongArray();
                unit.groundHandedOver = chunks.length > 0 ? chunks[0] : 0;
                chunks = hidden(key, loaded::surface, centerChunkX, centerChunkZ, near).toLongArray();
                if (chunks.length > 0) unit.handedOver = chunks[0];
            }
        }
    }

    private void show(Unit unit, float fade, long now, HorizonView view, double cameraX, double cameraY,
            double cameraZ, int minY) {
        if (unit.buffer == null) {
            return;
        }
        if (outlookHolds && unit.behindOf != outlook) {
            unit.behindOf = outlook;
            unit.behind = outlook.hidden.getOrDefault(unit, 0L);
        }
        if (outlookHolds && unit.outgoing == null && unit.behind == MeshCells.ALL) {
            hiddenUnits++;
            return;
        }
        int size = unit.key.size();
        double x = (double) unit.key.x * size - cameraX;
        double z = (double) unit.key.z * size - cameraZ;
        if (unit.outgoing != null && now - unit.appeared >= FADE_NANOS) finishTransition(unit);
        int low = unit.outgoing == null ? unit.minY : Math.min(unit.minY, unit.outgoing.minY);
        int high = unit.outgoing == null ? unit.maxY : Math.max(unit.maxY, unit.outgoing.maxY);
        if (!view.isVisible(x, low - cameraY, z, x + size, high - cameraY, z + size)) {
            return;
        }
        // Faces pointing away from the camera on the unit's far sides cannot be seen.
        int faces = 0;
        if (cameraY < unit.maxY) faces |= 1;
        if (cameraY > unit.minY || unit.built.shape != null) faces |= 2;
        if (z + size > 0) faces |= 4;
        if (z < 0) faces |= 8;
        if (x + size > 0) faces |= 16;
        if (x < 0) faces |= 32;
        unit.faces = faces;
        long behind = outlookHolds && unit.outgoing == null ? unit.behind : 0L;
        choose(unit, MeshCells.ALL & ~behind, view, x, cameraY - minY, z, minY);
        unit.fade = fade;
        unit.offset.set((float) x, (float) (minY - cameraY), (float) z);
        if (unit.outgoing != null) {
            var old = unit.outgoing;
            old.offset.set(unit.offset);
            old.faces = faces | 3;
            choose(old, MeshCells.ALL, view, x, cameraY - minY, z, minY);
            old.far = unit.far;
            old.hiddenEdges = unit.hiddenEdges;
            old.handedOver = unit.handedOver;
            old.groundHandedOver = unit.groundHandedOver;
            old.fade = -1.0F - unit.fade;
            visible.add(old);
            debugQuads += old.quads();
        }
        visible.add(unit);
        debugQuads += unit.quads();
    }

    /**
     * Draws this frame's solid distant faces again in a pass whose pipeline is already set, such as a shader pack's
     * terrain program; returns whether anything was drawn.
     */
    private Matrix4f drawRotation = new Matrix4f();
    private Vector4f drawLight = new Vector4f(1.0F);

    /**
     * Writes this frame's unit transforms again: the game's per-frame transform buffer is reused by later draws, so
     * the ones written before the units were drawn may be gone by the time a shader pack draws them again.
     */
    void refreshTransforms() {
        // All at once: one by one, each of them maps the buffer again.
        var transforms = new DynamicGpuData.Transform[visible.size()];
        for (int i = 0; i < transforms.length; i++) {
            var unit = visible.get(i);
            transforms[i] = new DynamicGpuData.Transform(drawRotation, drawLight, unit.offset, parameters(unit));
        }
        if (transforms.length == 0) return;
        var slices = RenderSystem.getDynamicUniforms().writeTransforms(transforms);
        for (int i = 0; i < slices.length; i++) visible.get(i).transform = slices[i];
    }

    boolean redrawOpaque(RenderPass pass, GpuBufferSlice projection) {
        if (visible.isEmpty() || atlas == null) {
            return false;
        }
        bindIndices(pass);
        pass.setUniform("Projection", projection);
        for (var unit : visible) {
            drawSolid(pass, unit, "AmethystFaces");
        }
        return true;
    }

    /** Draws this frame's see-through distant faces again, farthest first, in a pass whose pipeline is set. */
    boolean redrawClear(RenderPass pass, GpuBufferSlice projection) {
        if (visible.isEmpty() || atlas == null) {
            return false;
        }
        bindIndices(pass);
        pass.setUniform("Projection", projection);
        return drawClear(pass, "AmethystFaces");
    }

    private static void bindIndices(RenderPass pass) {
        var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setIndexBuffer(indices.getBuffer(INDEX_QUADS * 6), indices.type());
    }

    /** Works out which of a unit's solid faces to draw this frame, by the squares of it that may be seen. */
    private static void choose(Unit unit, long shown, HorizonView view, double x, double height, double z,
            int floor) {
        if (unit.ranges == null) unit.ranges = new int[MeshCells.ROOM];
        double size = unit.key.size();
        var cells = unit.cells;
        // Checking the squares of a small mesh would take longer than drawing them.
        if (unit.starts[6] > MeshCells.GAP
                && !view.holds(x, unit.minY - floor - height, z, x + size, unit.maxY - floor - height, z + size)) {
            // By quarters first: most lie wholly in view or out of it.
            double half = size / 2, square = size / MeshCells.SIDE;
            double low = unit.minY - floor - height, high = unit.maxY - floor - height;
            for (int quarter = 0; quarter < 4; quarter++) {
                int fromX = (quarter & 1) * MeshCells.SIDE / 2, fromZ = (quarter >> 1) * MeshCells.SIDE / 2;
                double quarterX = x + fromX * square, quarterZ = z + fromZ * square;
                boolean seen = view.isVisible(quarterX, low, quarterZ, quarterX + half, high, quarterZ + half);
                if (seen && view.holds(quarterX, low, quarterZ, quarterX + half, high, quarterZ + half)) continue;
                for (int i = 0; i < MeshCells.COUNT / 4; i++) {
                    int column = fromX + i % (MeshCells.SIDE / 2), row = fromZ + i / (MeshCells.SIDE / 2);
                    int cell = row * MeshCells.SIDE + column;
                    if ((shown & 1L << cell) == 0 || cells.high[cell] < cells.low[cell]) continue;
                    double cellX = x + column * square, cellZ = z + row * square;
                    if (!seen || !view.isVisible(cellX, cells.low[cell] - height, cellZ, cellX + square,
                            cells.high[cell] - height, cellZ + square)) shown &= ~(1L << cell);
                }
            }
        }
        double side = size / MeshCells.SIDE;
        int column = (int) Math.clamp(Math.floor(-x / side), -1.0, MeshCells.SIDE);
        int row = (int) Math.clamp(Math.floor(-z / side), -1.0, MeshCells.SIDE);
        int level = (int) Math.floor(height);
        if (unit.rangesOf == cells && unit.rangesShown == shown && unit.rangesFaces == unit.faces && unit.rangesColumn == column
                && unit.rangesRow == row && unit.rangesHeight == level) return;
        unit.rangesOf = cells;
        unit.rangesShown = shown;
        unit.rangesFaces = unit.faces;
        unit.rangesColumn = column;
        unit.rangesRow = row;
        unit.rangesHeight = level;
        unit.rangeCount = cells.ranges(x, height, z, size, unit.faces, shown, unit.ranges);
    }

    /** The unit's solid faces that can be seen from here. */
    private static void drawSolid(RenderPass pass, Unit unit, String faces) {
        if (unit.rangeCount == 0) return;
        pass.setUniform("DynamicTransforms", unit.transform);
        pass.setUniform(faces, unit.buffer);
        if (unit.rangeCount == 2 || !manyAtOnce()) {
            for (int i = 0; i < unit.rangeCount; i += 2) drawFaces(pass, unit.ranges[i], unit.ranges[i + 1]);
            return;
        }
        DRAWS.clear();
        for (int i = 0; i < unit.rangeCount; i += 2) {
            for (int first = unit.ranges[i], left = unit.ranges[i + 1]; left > 0; first += INDEX_QUADS, left -= INDEX_QUADS) {
                if (DRAWS.remaining() < 3) drawMany(pass);
                DRAWS.put(0).put(Math.min(INDEX_QUADS, left) * 6).put(first * 4);
            }
        }
        drawMany(pass);
    }

    /** First index, index count and first vertex of draws to submit together. Render thread only. */
    private static final IntBuffer DRAWS = ByteBuffer.allocateDirect(3 * 256 * Integer.BYTES).order(ByteOrder.nativeOrder())
        .asIntBuffer();
    private static Boolean manyAtOnce;

    private static boolean manyAtOnce() {
        if (manyAtOnce == null) {
            var info = RenderSystem.getDevice().getDeviceInfo();
            manyAtOnce = info.features().multiDrawDirectInterleaved()
                && info.limits().maxMultiDrawDirectInterleavedDrawCount() >= DRAWS.capacity() / 3;
        }
        return manyAtOnce;
    }

    private static void drawMany(RenderPass pass) {
        DRAWS.flip();
        if (DRAWS.hasRemaining()) pass.multiDrawIndexed(DRAWS, 1, 0, DRAWS.remaining() / 3);
        DRAWS.clear();
    }

    /** See-through faces, farthest units first, so nearer water blends over farther water. */
    private boolean drawClear(RenderPass pass, String faces) {
        boolean any = false;
        for (int i = visible.size() - 1; i >= 0; i--) {
            var unit = visible.get(i);
            int count = unit.starts[7] - unit.starts[6];
            if (count > 0) {
                pass.setUniform("DynamicTransforms", unit.transform);
                pass.setUniform(faces, unit.buffer);
                drawFaces(pass, unit.starts[6], count);
                any = true;
            }
        }
        return any;
    }

    private static final int INDEX_QUADS = 8192;

    private static void drawFaces(RenderPass pass, int first, int count) {
        while (count > 0) {
            int batch = Math.min(INDEX_QUADS, count);
            pass.drawIndexed(batch * 6, 1, 0, first * 4, 0);
            first += batch;
            count -= batch;
        }
    }

    void draw(RenderPass pass, GpuBufferSlice projection, GpuBufferSlice fog) {
        if (visible.isEmpty() || pipelineFailed || atlas == null) {
            return;
        }
        var pipeline = GamePipelines.compiled(HorizonPipeline.VOXEL_PIPELINE, pass);
        if (pipeline == null) {
            pipelineFailed = true;
            LoggerFactory.getLogger("Amethyst Renderer").warn("The voxel terrain pipeline is unavailable");
            return;
        }
        var blocks = LodModels.view();
        var lightmap = Minecraft.getInstance().gameRenderer.levelLightmap();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST, true);
        var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        var indexBuffer = indices.getBuffer(INDEX_QUADS * 6);
        pass.setPipeline(pipeline);
        pass.setIndexBuffer(indexBuffer, indices.type());
        pass.setUniform("Projection", projection);
        pass.setUniform("Fog", fog);
        GamePipelines.texture(pass, "Sampler0", blocks, nearest);
        GamePipelines.texture(pass, "Sampler2", lightmap, linear);
        boolean anyClear = false;
        for (var unit : visible) {
            drawSolid(pass, unit, "Faces");
            anyClear |= unit.starts[7] > unit.starts[6];
        }
        if (!anyClear) {
            return;
        }
        var clear = GamePipelines.compiled(HorizonPipeline.VOXEL_CLEAR_PIPELINE, pass);
        if (clear == null) {
            return;
        }
        pass.setPipeline(clear);
        pass.setIndexBuffer(indexBuffer, indices.type());
        pass.setUniform("Projection", projection);
        pass.setUniform("Fog", fog);
        GamePipelines.texture(pass, "Sampler0", blocks, nearest);
        GamePipelines.texture(pass, "Sampler2", lightmap, linear);
        drawClear(pass, "Faces");
    }

    void clear() {
        generation++;
        builds = 0;
        results.clear();
        for (var unit : units.values()) {
            unit.target = null;
            release(unit);
        }
        planning.clear();
        pending.clear();
        units.clear();
        leaves.clear();
        drawn.clear();
        leaving.clear();
        shownKeys.clear();
        settling.clear();
        visible.clear();
        outlook = null;
        spare.forEach(TexelViews::close);
        spare.clear();
        pipelineFailed = false;
    }

    @Override
    public void close() {
        clear();
    }
}
