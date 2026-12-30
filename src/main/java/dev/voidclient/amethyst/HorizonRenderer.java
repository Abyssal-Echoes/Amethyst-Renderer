package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.slf4j.LoggerFactory;

/**
 * Everything past the normal render distance: keeps track of the land around the player for as long as a world is open,
 * and draws it, as {@link VoxelLod} near and as {@link FarWorld} out to the edge of the world.
 */
public final class HorizonRenderer implements AutoCloseable {
    private static final int MIN_BUFFER_BYTES = 16 * 1024;
    private static final long PLAN_INTERVAL = 100_000_000L;
    /** How long to wait after something went wrong. */
    private static final long RETRY_INTERVAL = 1_000_000_000L;
    private static final long COVERAGE_INTERVAL = 1_000_000_000L;
    private static volatile Session active;
    /** The projection that the normal terrain uses in this frame. */
    private static final Matrix4f LEVEL_PROJECTION = new Matrix4f();
    /** How far the fog at the render distance has moved away, from 0 to 1. Render thread only. */
    private static float fogRelease;
    private static float fogReleaseDistance;
    /** For the debug screen. Written on the render thread. */
    private static volatile int debugUnits;
    private static volatile int debugVisible;
    private static volatile long debugQuads;
    private static volatile boolean debugBuilding;
    private static volatile String debugWorld;

    private final HorizonView view = new HorizonView();
    private final VoxelLod lod = new VoxelLod();
    private boolean voxelReady;
    private Session session;
    private long nextPlan;
    private final FogBlock fog = new FogBlock();
    private final FogBlock worldFog = new FogBlock();
    private final FarWorld world = new FarWorld();
    private boolean worldReady;
    private boolean covered;
    private boolean missedCoverage;
    private long nextCoverage;
    private long lastFrame;
    private ProjectionMatrixBuffer projection;
    private GpuBufferSlice projectionUniform;

    private record Session(ClientLevel level, String key, BackgroundTerrain background,
            LoadedScan scan, SavedTerrainImport saved, VoxelIngest voxels, SentTerrain sent) {
        void close() {
            saved.close();
            background.close();
            voxels.close();
        }
    }

    /**
     * Remembers the chunks that were already loaded when a session started. New chunks are remembered as they
     * arrive, but without this the area around the player would stay unknown until it was received again, which
     * leaves a gap past a render distance limit and keeps the fog from moving back.
     */
    static final class LoadedScan {
        /** Sampling a chunk takes a few microseconds, so this keeps each tick well under a millisecond. */
        static final int CHUNKS_PER_TICK = 48;
        private int centerX;
        private int centerZ;
        private int radius = -1;
        private int index;

        /** Returns the next chunk to check as {x, z}, or null once the square around the center is done. */
        int[] next(int[] out) {
            int side = 2 * radius + 1;
            if (radius < 0 || index >= side * side) {
                return null;
            }
            // Nearest rings first, so the area just past the render distance fills in early.
            int ring = ring(index);
            int start = ring == 0 ? 0 : (2 * ring - 1) * (2 * ring - 1);
            int step = index - start;
            int edge = Math.max(1, 2 * ring);
            int along = step % edge;
            int x;
            int z;
            switch (ring == 0 ? 0 : step / edge) {
                case 0 -> { x = -ring + along; z = -ring; }
                case 1 -> { x = ring; z = -ring + along; }
                case 2 -> { x = ring - along; z = ring; }
                default -> { x = -ring; z = ring - along; }
            }
            index++;
            out[0] = centerX + x;
            out[1] = centerZ + z;
            return out;
        }

        void start(int centerX, int centerZ, int radius) {
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.radius = radius;
            this.index = 0;
        }

        boolean started() {
            return radius >= 0;
        }

        private static int ring(int index) {
            int ring = 0;
            while ((2 * ring + 1) * (2 * ring + 1) <= index) {
                ring++;
            }
            return ring;
        }
    }

    interface LoadedChunks {
        boolean has(int chunkX, int chunkZ);

        /** Whether at least the chunk's surface is drawn. The sea floor under it may still be on its way. */
        default boolean surface(int chunkX, int chunkZ) {
            return has(chunkX, chunkZ);
        }
    }

    /** The game's chunk sections, set each frame by the level renderer. */
    public static volatile ViewArea sections;
    /** The game's section builder, whose shared buffers say whether a built section has been uploaded. */
    public static volatile SectionRenderDispatcher dispatcher;

    /** Whether distant terrain is drawn this session, so chunks it already showed need no fade-in from the fog. */
    public static boolean running() {
        return active != null;
    }

    /**
     * Chunks whose surface normal terrain draws: loaded, and the sections from the top down to the lowest surface
     * block built and uploaded. Distant terrain keeps a chunk until then, so a chunk being handed over never leaves
     * a see-through gap. Under water it keeps its ground until the real sea floor is built too, or the sky showed
     * through the water as pale patches.
     */
    static LoadedChunks drawable(ClientLevel level) {
        var source = level.getChunkSource();
        var area = sections;
        var builder = dispatcher;
        if (area == null || builder == null) return source::hasChunk;
        if (handoverLevel != level) {
            handoverLevel = level;
            HANDOVER.clear();
        }
        long now = System.nanoTime();
        if (now - handoverSwept > 1_000_000_000L) {
            handoverSwept = now;
            HANDOVER.values().removeIf(entry -> now - entry.asked > 5_000_000_000L);
        }
        var center = area.getCameraSectionPos();
        var position = new BlockPos.MutableBlockPos();
        return new LoadedChunks() {
            @Override
            public boolean has(int chunkX, int chunkZ) {
                var entry = entry(chunkX, chunkZ);
                return entry != null && entry.drawn && entry.floorDrawn;
            }

            @Override
            public boolean surface(int chunkX, int chunkZ) {
                var entry = entry(chunkX, chunkZ);
                return entry != null && entry.drawn;
            }

            private Handover entry(int chunkX, int chunkZ) {
                long key = ChunkPos.pack(chunkX, chunkZ);
                var entry = HANDOVER.get(key);
                if (entry != null && entry.asked == now) return entry;
                var chunk = source.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                if (chunk == null) {
                    if (entry != null) HANDOVER.remove(key);
                    return null;
                }
                if (entry == null || entry.chunk != chunk) {
                    entry = new Handover(chunk);
                    HANDOVER.put(key, entry);
                }
                entry.asked = now;
                // Drawn stays drawn until the game moves its sections along with the camera. Any other change, such as a
                // mesh thrown away, may take a few frames to be seen here: looking at every section of every chunk in
                // each frame was a tenth of the whole frame's work.
                if (entry.drawn && entry.floorDrawn && entry.area == area && center.equals(entry.center)
                        && now - entry.checked < RECHECK_NANOS) {
                    return entry;
                }
                entry.checked = now;
                entry.area = area;
                entry.center = center;
                entry.drawn = drawn(entry, area, builder, position, now);
                if (!entry.drawn) {
                    entry.surfaceSince = 0;
                } else if (!entry.floorDrawn) {
                    if (entry.surfaceSince == 0) entry.surfaceSince = now;
                    // The game may leave a sea floor unbuilt for many seconds. In open water distant ground can stay
                    // that long, being under water; beside land or ice it would poke out of the real blocks.
                    entry.floorDrawn = !entry.openWater && now - entry.surfaceSince > FLOOR_WAIT_NANOS
                        || built(entry, area, builder, position, entry.bottom - 1, entry.floor);
                }
                return entry;
            }
        };
    }

    /** What is known about handing one loaded chunk over to normal terrain. Render thread only. */
    private static final class Handover {
        final ChunkAccess chunk;
        int bottom;
        /** The lowest section of the sea floor, or {@code bottom} where the lowest surface is not water. */
        int floor;
        /** Whether all of the chunk seems to be under water. */
        boolean openWater;
        boolean floorDrawn;
        long surfaceSince;
        long measured;
        long asked;
        /** When and for which sections the game had {@link #drawn} was last worked out. */
        long checked;
        ViewArea area;
        SectionPos center;
        boolean drawn;

        Handover(ChunkAccess chunk) {
            this.chunk = chunk;
        }
    }

    private static final Long2ObjectOpenHashMap<Handover> HANDOVER = new Long2ObjectOpenHashMap<>();
    private static ClientLevel handoverLevel;
    private static long handoverSwept;
    private static final long RECHECK_NANOS = 50_000_000L;

    /**
     * Drawn once the sections that make a chunk's surface are built and uploaded: every one with blocks from the top
     * down to the lowest surface block. Counting any built section could hide distant water over a chunk whose sea
     * floor was built before its water. Requiring every section drew distant terrain over the real ground around the
     * player instead: the game builds a section only once it has been in view, so sections under the ground can stay
     * unbuilt for good. From then on built is enough: a changed section waits a moment for its upload, and distant
     * terrain coming back for that would flash over the real ground.
     */
    private static boolean drawn(Handover entry, ViewArea area,
            SectionRenderDispatcher builder,
            BlockPos.MutableBlockPos position, long now) {
        var chunk = entry.chunk;
        // Finding the lowest surface block reads 256 heights, too much to repeat for every chunk in each plan.
        if (entry.measured == 0 || !entry.drawn && now - entry.measured > 1_000_000_000L) {
            entry.measured = now;
            int lowest = Integer.MAX_VALUE;
            for (int i = 0; i < 256; i++) {
                lowest = Math.min(lowest, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, i & 15, i >> 4));
            }
            entry.bottom = Math.max(area.minSectionY(), lowest >> 4);
            entry.floor = Math.max(area.minSectionY(), Math.min(entry.bottom, seaFloor(entry) >> 4));
        }
        var chunkSections = chunk.getSections();
        boolean any = false;
        for (int y = area.maxSectionY(); y >= entry.bottom; y--) {
            int index = chunk.getSectionIndexFromSectionY(y);
            if (index < 0 || index >= chunkSections.length || chunkSections[index].hasOnlyAir()) continue;
            any = true;
            position.set(chunk.getPos().x() << 4, y << 4, chunk.getPos().z() << 4);
            var section = area.getRenderSectionAt(position);
            if (section == null || !section.getRenderOrigin().equals(position)) return false;
            var mesh = section.getSectionMesh();
            if (entry.drawn ? mesh == null || mesh == CompiledSectionMesh.UNCOMPILED
                    : !TerrainBatches.uploaded(builder, mesh)) {
                return false;
            }
        }
        return any;
    }

    private static final long FLOOR_WAIT_NANOS = 2_000_000_000L;

    /** The lowest block under water in 16 of a chunk's columns, or a large number without water. Notes open water. */
    private static int seaFloor(Handover entry) {
        var chunk = entry.chunk;
        entry.openWater = true;
        var position = new BlockPos.MutableBlockPos();
        int lowest = Integer.MAX_VALUE;
        for (int i = 0; i < 16; i++) {
            int x = (i & 3) * 5, z = (i >> 2) * 5;
            int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z), y = top;
            while (y > chunk.getMinY() && !chunk.getFluidState(position.set(x, y, z)).isEmpty()) y--;
            if (y != top) {
                lowest = Math.min(lowest, y);
            } else {
                entry.openWater = false;
            }
        }
        return lowest;
    }

    /** Whether every section with blocks between two heights of a chunk is built and uploaded. */
    private static boolean built(Handover entry, ViewArea area,
            SectionRenderDispatcher builder,
            BlockPos.MutableBlockPos position, int from, int to) {
        var chunkSections = entry.chunk.getSections();
        for (int y = from; y >= to; y--) {
            int index = entry.chunk.getSectionIndexFromSectionY(y);
            if (index < 0 || index >= chunkSections.length || chunkSections[index].hasOnlyAir()) continue;
            position.set(entry.chunk.getPos().x() << 4, y << 4, entry.chunk.getPos().z() << 4);
            var section = area.getRenderSectionAt(position);
            if (section == null || !section.getRenderOrigin().equals(position)
                    || !TerrainBatches.uploaded(builder, section.getSectionMesh())) return false;
        }
        return true;
    }

    public static void update(Minecraft minecraft) {
        var profile = GraphicsProfiles.active(minecraft);
        int distance = GraphicsProfiles.horizonDistance();
        if (distance == 0 || profile == null || !TerrainBatches.isVulkan() || minecraft.level.dimensionType().hasCeiling()) {
            if (active != null) {
                active.close();
            }
            active = null;
            // The previous world's sections and their buffers, kept alive until the next frame sets them again.
            sections = null;
            dispatcher = null;
            HANDOVER.clear();
            handoverLevel = null;
        } else if (active == null || active.level != minecraft.level || !active.key.equals(profile.dimension())) {
            long fingerprint = GameWorldgen.fingerprint(minecraft.level);
            String cacheKey = profile.dimension() + "|" + fingerprint;
            if (active != null) {
                active.close();
            }
            var voxels = new VoxelIngest(cacheKey, minecraft.level);
            active = new Session(minecraft.level, profile.dimension(),
                new BackgroundTerrain(TerrainUsage.shapeFolder(cacheKey)), new LoadedScan(), new SavedTerrainImport(), voxels,
                new SentTerrain(voxels.store, minecraft.level.dimension().identifier().toString()));
        }
        var session = active;
        if (session != null) {
            scanLoaded(minecraft, session);
            session.voxels.retryMissed(session.level.getChunkSource());
            session.voxels.submitEdited(session.level.getChunkSource(), System.nanoTime());
            importSaved(minecraft, session, distance);
            session.sent.tick(minecraft, minecraft.options.getEffectiveRenderDistance(), distance);
            session.background.tick(minecraft, session.voxels, session.saved, profile.world(), distance);
        }
    }

    private static void scanLoaded(Minecraft minecraft, Session session) {
        var player = minecraft.player;
        if (player == null) {
            return;
        }
        if (!session.scan.started()) {
            // The client keeps chunks a little past the render distance, so look that far.
            int radius = Math.min(64, Math.max(minecraft.options.renderDistance().get(),
                minecraft.options.getEffectiveRenderDistance()) + 3);
            session.scan.start(player.chunkPosition().x(), player.chunkPosition().z(), radius);
        }
        var source = session.level.getChunkSource();
        int[] position = new int[2];
        for (int i = 0; i < LoadedScan.CHUNKS_PER_TICK && session.scan.next(position) != null; i++) {
            var chunk = source.getChunk(position[0], position[1], ChunkStatus.FULL, false);
            if (chunk instanceof LevelChunk loaded) {
                session.voxels.submit(loaded);
            }
        }
    }

    private static void importSaved(Minecraft minecraft, Session session, int far) {
        var server = minecraft.getSingleplayerServer();
        var player = minecraft.player;
        if (server == null || player == null) {
            return;
        }
        var level = server.getLevel(session.level.dimension());
        if (level != null) {
            session.saved.tick(server, level, session.voxels, player.chunkPosition().x(),
                player.chunkPosition().z(), far);
        }
    }

    public static void remember(ClientLevel level, LevelChunk chunk, boolean unloading) {
        var session = active;
        if (session != null && session.level == level && chunk != null) {
            session.voxels.submit(chunk, unloading);
        }
    }

    /** A block of a loaded chunk became another one. Client thread. */
    public static void edited(ClientLevel level, int chunkX, int chunkZ) {
        var session = active;
        if (session != null && session.level == level) {
            session.voxels.edited(chunkX, chunkZ, System.nanoTime());
        }
    }

    static BackgroundTerrain background() {
        var session = active;
        return session == null ? null : session.background;
    }

    static TerrainUsage.Snapshot diskUsage() {
        var session = active;
        return session == null ? null : session.background.usage.read(session.background.shapeFolder,
            session.voxels.store.folder);
    }

    /** Takes a message about distant terrain from the server. Client thread. */
    public static void receiveTerrain(byte[] data) {
        var session = active;
        if (session != null) session.sent.receive(data);
    }

    /** What the server sends of this dimension, for the settings, or null when distant terrain is off. */
    static String serverTerrainStatus() {
        var session = active;
        return session == null ? null : session.sent.status();
    }

    static String generationLine() {
        var session = active;
        var sent = session == null ? null : session.sent.debugLine();
        if (sent != null) return sent;
        var background = background();
        return background == null ? null : background.debugLine();
    }

    /** One line for the F3 screen, or null when distant terrain is off. */
    public static String debugLine() {
        if (active == null) {
            return null;
        }
        return String.format(Locale.ROOT, "Distant: %d/%d units, %dk faces, fog %d%%%s, %d stored%s",
            debugVisible, debugUnits, debugQuads / 1000, Math.round(fogRelease * 100.0F),
            debugBuilding ? ", building" : "", VoxelStore.ingested(),
            active.voxels.queued() > 0 ? ", " + active.voxels.queued() + " queued" : "")
            + (debugWorld == null ? "" : ", world " + debugWorld);
    }

    /** How far the camera must see for distant terrain: its radius across a diagonal, or zero when it is off. */
    public static float depthFar() {
        int distance = GraphicsProfiles.horizonDistance();
        return active == null || distance == 0 ? 0.0F : distance * 16.0F * 1.5F + 512.0F;
    }

    public static void captureProjection(Matrix4fc level) {
        LEVEL_PROJECTION.set(level);
    }

    /** The projection the world was drawn with this frame, including view bobbing. */
    public static Matrix4fc levelProjection() {
        return LEVEL_PROJECTION;
    }

    /** How far real terrain reaches while distant terrain is drawn beyond it, in blocks, or 0. */
    public static float cloudReach() {
        return active == null ? 0.0F : Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0F;
    }

    /**
     * Moves the fog that hides the edge of normal terrain, but only while distant terrain surrounds it, and thins the
     * haze of clear weather, which would otherwise be solid after 1024 blocks.
     *
     * @param height the camera's height over the sea, in blocks
     */
    public static void adjustRenderDistanceFog(FogData fog, double height) {
        if (fogRelease <= 0.0F || active == null || fogReleaseDistance <= fog.renderDistanceEnd) {
            return;
        }
        HorizonView.blendFog(fog, 0.0F, fogReleaseDistance * HorizonView.CLEAR_HAZE,
            fogRelease * HorizonView.clearness(fog));
        // From high up normal terrain is farther away than the render distance too. With fog thicker than that of the
        // distant terrain around it, it stood out as a pale disc below the player.
        float near = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0F;
        float[] range = HorizonView.fog(fog, near, fogReleaseDistance);
        HorizonView.blendFog(fog, range[0], range[1],
            fogRelease * (float) Math.clamp(height * 2.0 / near - 1.0, 0.0, 1.0));
        fog.renderDistanceStart += (fogReleaseDistance - fog.renderDistanceStart) * fogRelease;
        fog.renderDistanceEnd += (fogReleaseDistance - fog.renderDistanceEnd) * fogRelease;
    }

    public void prepare(CameraRenderState camera) {
        voxelReady = false;
        var current = active;
        if (session != current) {
            clear();
            session = current;
        }
        if (current == null) {
            fogRelease = 0.0F;
            return;
        }
        long now = System.nanoTime();
        var profiler = Profiler.get();
        int near = Minecraft.getInstance().options.getEffectiveRenderDistance();
        int far = GraphicsProfiles.horizonDistance();
        try {
            if (lod.planning() || now >= nextPlan) profiler.push("distantPlan");
            if (lod.planning()) {
                lod.continuePlan(planShare(now));
                profiler.pop();
            } else if (now >= nextPlan) {
                nextPlan = now + PLAN_INTERVAL;
                var drawn = drawable(current.level);
                var source = current.level.getChunkSource();
                lod.plan(current.voxels.store, source::hasChunk, drawn, camera.pos.x, camera.pos.z,
                    near, far, now, current.voxels, current.background.shapes(), view, camera.pos.y);
                if (System.nanoTime() - now < planShare(now)) lod.continuePlan(planShare(now));
                profiler.pop();
            }
            if (now - nextCoverage >= 0) {
                nextCoverage = now + COVERAGE_INTERVAL;
                // Two misses in a row before the fog comes back in, so a gap of one check cannot pulse it.
                boolean coveredNow = lod.covers(current.voxels.store, camera.blockPos.getX() >> 4,
                    camera.blockPos.getZ() >> 4, near);
                covered = coveredNow || covered && !missedCoverage;
                missedCoverage = !coveredNow;
            }
            profiler.push("distantUpload");
            lod.upload(current.voxels, now);
            profiler.pop();
        } catch (RuntimeException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Could not update distant terrain", exception);
            clear();
            nextPlan = System.nanoTime() + RETRY_INTERVAL;
            return;
        }
        if (camera.isPanoramicMode) {
            return;
        }
        boolean allowed = canSeeFar(camera);
        updateFogRelease(allowed && covered, far, now);
        if (allowed) {
            profiler.push("distantDraw");
            prepareDraw(camera, near, far);
            profiler.pop();
        }
    }

    /** How long a frame may plan: a twentieth of it, so that at low frame rates a plan is done in one or two. */
    private long planShare(long now) {
        return Math.clamp((now - lastFrame) / 20, 100_000L, 5_000_000L);
    }

    /** Fluids and effects such as blindness hide everything far away. */
    private static boolean canSeeFar(CameraRenderState camera) {
        return camera.fogType != FogType.LAVA && camera.fogType != FogType.WATER
            && camera.fogType != FogType.POWDER_SNOW && !camera.entityRenderState.doesMobEffectBlockSky;
    }

    private void updateFogRelease(boolean release, int far, long now) {
        float step = Math.min(1.0F, (now - lastFrame) * 1.0e-9F);
        lastFrame = now;
        fogRelease = release ? Math.min(1.0F, fogRelease + step) : Math.max(0.0F, fogRelease - step);
        fogReleaseDistance = far * 16.0F;
    }

    static long bufferSize(int bytes) {
        return Math.max(MIN_BUFFER_BYTES, Integer.highestOneBit(Math.max(1, bytes - 1)) * 2L);
    }

    private void prepareDraw(CameraRenderState camera, int near, int far) {
        var cameraProjection = HorizonView.projection(LEVEL_PROJECTION);
        view.set(cameraProjection, camera.viewRotationMatrix);
        // The lightmap already darkens distant terrain at night.
        var light = new Vector4f(1.0F, 1.0F, 1.0F, 1.0F);
        lod.handOver(drawable(session.level), view, camera.pos.x, camera.pos.y, camera.pos.z, near);
        lod.prepareDraw(view, camera.pos.x, camera.pos.y, camera.pos.z, camera.viewRotationMatrix, light,
            session.voxels.store.minY);
        debugUnits = lod.unitCount();
        debugVisible = lod.drawnCount();
        debugQuads = lod.quadCount();
        debugBuilding = lod.building();
        if (projection == null) {
            projection = new ProjectionMatrixBuffer("Amethyst horizon projection");
        }
        int edge = ShaderPacks.drawsDistant() && !ShaderPacks.drawsFar() ? far : GraphicsProfiles.farDistance();
        worldReady = edge > far && session.background.shapes() != null;
        if (worldReady) {
            world.prepare(session.background.shapes(), view, camera.pos.x, camera.pos.y, camera.pos.z, far * 16.0,
                edge * 16.0, camera.viewRotationMatrix,
                HorizonView.skyLight(Minecraft.getInstance().gameRenderer.gameRenderState().lightmapRenderState),
                System.nanoTime());
            debugWorld = world.drawnCount() + "/" + world.tileCount() + (world.complete() ? "" : " building");
        } else {
            debugWorld = null;
        }
        reach = (worldReady ? edge : far) * 16;
        writeFog(camera.fogData, near * 16.0F, far * 16.0F, reach);
        projectionUniform = projection.getBuffer(cameraProjection);
        voxelReady = lod.drawnCount() > 0;
    }

    /**
     * Uses the game's fog layout, but for its last two values; also hides the outer edge of the distant terrain, which
     * ends at {@code edge}.
     */
    private void writeFog(FogData game, float near, float far, float edge) {
        float[] range = HorizonView.fog(game, near, far);
        fog.write(game, range[0], range[1], edge,
            // In place of the sky and cloud ends, which distant terrain does not use.
            game.environmentalStart, game.environmentalEnd);
        if (edge <= far) return;
        // Past the voxels the haze goes on from where it is there, but slower.
        float reached = Math.clamp((far - range[0]) / (range[1] - range[0]), 0.0F, 0.95F);
        float length = (Math.min(edge, far * 16.0F) - far) / Math.min(0.35F, 0.95F - reached + 1.0e-3F);
        worldFog.write(game, far - reached * length, far - reached * length + length, edge, 0.0F, 0.0F);
    }

    /** A fog block of distant terrain, written again only when it changes. */
    private static final class FogBlock {
        private float[] values;
        private ByteBuffer data;
        private GpuBuffer buffer;

        void write(FogData game, float start, float end, float edge, float ownStart, float ownEnd) {
            var next = new float[] {game.color.x, game.color.y, game.color.z, game.color.w,
                start, end, edge * 0.9F, edge, ownStart, ownEnd, 0.0F, 0.0F};
            if (buffer != null && Arrays.equals(next, values)) {
                return;
            }
            if (buffer == null) {
                buffer = RenderSystem.getDevice().createBuffer(() -> "Amethyst distant fog",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, (long) FogRenderer.FOG_UBO_SIZE);
                data = ByteBuffer.allocateDirect(FogRenderer.FOG_UBO_SIZE).order(ByteOrder.nativeOrder());
            }
            values = next;
            data.clear();
            data.asFloatBuffer().put(next, 0, data.capacity() / Float.BYTES);
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice(), data);
        }

        void close() {
            if (buffer != null) buffer.close();
            buffer = null;
        }
    }

    /** The distant terrain drawn this frame, for shader packs that draw it again with their own programs. */
    private static HorizonRenderer drawn;

    /** How far any distant terrain reaches in this frame, in blocks, as shader packs are told. */
    private static int reach;

    /**
     * The most that packs are told, 16,384 chunks. They measure clouds, fog and light shafts by it, and with the whole
     * world Photon's picture was black. Land farther than this is drawn too, in the fog they have there.
     */
    private static final int PACK_REACH = 262_144;

    static int reach() {
        return Math.min(PACK_REACH, Math.max(reach, Math.max(GraphicsProfiles.horizonDistance(), 0) * 16));
    }

    /** Readies this frame's distant terrain to be drawn again; call before opening the pass that draws it. */
    static void prepareRedraw() {
        var renderer = drawn;
        if (renderer != null && renderer.voxelReady) {
            renderer.lod.refreshTransforms();
            if (renderer.worldReady) renderer.world.refreshTransforms();
        }
    }

    /** Whether there is distant terrain in this frame. */
    static boolean drawing() {
        return drawn != null && drawn.voxelReady;
    }

    /** Draws this frame's solid distant terrain again with the pipeline set on the pass; returns whether it did. */
    static boolean redrawOpaque(RenderPass pass) {
        var renderer = drawn;
        return renderer != null && renderer.voxelReady && renderer.session == active
            && renderer.lod.redrawOpaque(pass, renderer.projectionUniform);
    }

    /** Draws the land past the blocks with the shader pack's program for it set on the pass. */
    static void redrawFar(RenderPass pass) {
        var renderer = drawn;
        if (renderer != null && renderer.voxelReady && renderer.worldReady && renderer.session == active) {
            renderer.world.redraw(pass, renderer.projectionUniform);
        }
    }

    /** Draws this frame's see-through distant terrain again with the pipeline set on the pass. */
    static boolean redrawClear(RenderPass pass) {
        var renderer = drawn;
        return renderer != null && renderer.voxelReady && renderer.session == active
            && renderer.lod.redrawClear(pass, renderer.projectionUniform);
    }

    public void draw(RenderPass pass) {
        drawn = null;
        if (!voxelReady || session != active) return;
        drawn = this;
        // A shader pack's own program draws it, once the pack has drawn the near terrain in front of it.
        if (ShaderPacks.drawsDistant()) return;
        lod.draw(pass, projectionUniform, fog.buffer.slice());
        if (worldReady) world.draw(pass, projectionUniform, worldFog.buffer.slice());
        // Whatever the game draws next in this pass expects its own.
        pass.setUniform("Projection", RenderSystem.getProjectionMatrixBuffer());
        pass.setUniform("Fog", RenderSystem.getShaderFog());
    }

    private void clear() {
        lod.clear();
        world.clear();
        voxelReady = false;
        worldReady = false;
        nextPlan = 0;
        nextCoverage = 0;
        covered = false;
        fogRelease = 0.0F;
    }

    /** The atlas is shared across worlds. Release it only at renderer shutdown, never on a level reset. */
    public void closeAll() {
        close();
        LodModels.close();
    }

    @Override
    public void close() {
        clear();
        world.close();
        fog.close();
        worldFog.close();
        if (projection != null) {
            projection.close();
            projection = null;
        }
    }
}
