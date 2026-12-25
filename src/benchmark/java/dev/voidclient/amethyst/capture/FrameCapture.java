package dev.voidclient.amethyst.capture;

import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;
import org.slf4j.LoggerFactory;

/** Measures presented frame intervals without writing to disk during a capture. */
public final class FrameCapture {
    private static final String OUTPUT = System.getProperty("amethyst.capture.path");
    public static final boolean ENABLED = OUTPUT != null && !OUTPUT.isBlank();

    private static final long WARMUP = Long.getLong("amethyst.capture.warmupSeconds", 30L) * 1_000_000_000L;
    private static final long DURATION = Long.getLong("amethyst.capture.seconds", 30L) * 1_000_000_000L;
    private static final int PAN_DEGREES_PER_SECOND = Integer.getInteger("amethyst.capture.panDegreesPerSecond", 0);
    /** Zero disables the route. Anything invalid becomes NaN, which fails the capture instead of measuring the wrong scene. */
    private static final double FLY_SPEED = parseSpeed(System.getProperty("amethyst.capture.flyBlocksPerSecond"));
    private static final boolean FLYING = FLY_SPEED != 0.0;
    private static final double MAX_FLY_SPEED = 100.0;
    /** benchmark.ps1 writes this file only into its disposable copy of a save. */
    private static final String COPY_MARKER = "amethyst-benchmark-copy";
    /** A larger jump than this between frames means something other than the route moved the player. */
    private static final double CORRECTION_DISTANCE = 1.0;
    private static ClientLevel routeLevel;
    private static LocalPlayer routePlayer;
    /** Both are published by the server thread once it has put its player in spectator mode. */
    private static volatile ServerPlayer routeServerPlayer;
    private static volatile String routeServerError;
    private static boolean routePrepared;
    private static boolean routeApplied;
    private static boolean routeStarted;
    private static boolean routeValid;
    private static String routeError;
    private static double originX;
    private static double originY;
    private static double originZ;
    private static float routeYaw;
    private static float routePitch;
    private static double appliedX;
    private static double appliedZ;
    private static double clientEndOffset = Double.NaN;
    private static double serverEndOffset = Double.NaN;
    private static double maxClientOffset;
    private static double maxServerOffset;
    private static long start;
    private static long previous;
    private static float initialYaw;
    private static float initialPitch;
    /** Large enough that a normal capture never has to grow its arrays and cause a slow frame. */
    private static final int INITIAL_FRAMES = ENABLED ? 262_144 : 0;
    private static final GarbageCollectorMXBean[] COLLECTORS = ENABLED
        ? ManagementFactory.getGarbageCollectorMXBeans().toArray(new GarbageCollectorMXBean[0])
        : new GarbageCollectorMXBean[0];
    /** Missing when another renderer, or an older Amethyst build, is being measured. */
    private static final MethodHandle REBUILDS = findRebuildCounter();
    private static long[] frames = new long[INITIAL_FRAMES];
    private static int[] collections = new int[INITIAL_FRAMES];
    private static int[] ticks = new int[INITIAL_FRAMES];
    private static int[] rebuilds = new int[INITIAL_FRAMES];
    private static long previousCollections;
    private static long previousTick;
    private static long previousRebuilds;
    private static int count;
    private static boolean written;
    private static boolean opened;
    private static boolean acceptedWarning;
    private static boolean screenshot;
    /** With amethyst.capture.screenshot, how many frames in a row to save, to compare motion with other renderers. */
    private static final int SCREENSHOTS = Integer.getInteger("amethyst.capture.screenshots", 1);
    private static int screenshots;
    /** Seconds after joining at which to save a screenshot as well, in order, to see how fast distant terrain appears. */
    private static final double[] SHOTS_AT = Arrays.stream(System.getProperty("amethyst.capture.shotsAt", "").split(","))
        .filter(text -> !text.isBlank()).mapToDouble(Double::parseDouble).toArray();
    private static int shotsTaken;

    public static void onFrame(Minecraft minecraft) {
        if (written) {
            return;
        }
        String world = System.getProperty("amethyst.capture.world");
        if (!opened && world != null && minecraft.gui.overlay() == null
                && minecraft.gui.screen() instanceof TitleScreen title) {
            opened = true;
            minecraft.createWorldOpenFlows().openWorld(world, () -> minecraft.gui.setScreen(title));
            return;
        }
        if (opened && !acceptedWarning && minecraft.gui.screen() instanceof ConfirmScreen confirmation
                && "Amethyst Renderer requires Vulkan".equals(confirmation.getTitle().getString())) {
            acceptedWarning = true;
            confirmation.children().stream()
                .filter(child -> child instanceof Button button
                    && "Continue".equals(button.getMessage().getString()))
                .map(Button.class::cast)
                .findFirst().orElseThrow().onPress(null);
            return;
        }
        if (minecraft.level == null || minecraft.player == null || minecraft.gui.screen() != null
                || minecraft.gui.overlay() != null) {
            if (routeStarted) {
                // Restarting would fly over chunks this run has already generated.
                failRoute(minecraft, "the route was interrupted");
                return;
            }
            start = 0;
            count = 0;
            return;
        }

        long now = System.nanoTime();
        long collectionCount = collectionCount();
        long tick = minecraft.level.getGameTime();
        long rebuildCount = rebuildCount();
        if (start == 0) {
            start = now;
            previous = now;
            previousCollections = collectionCount;
            previousTick = tick;
            previousRebuilds = rebuildCount;
            initialYaw = minecraft.player.getYRot();
            initialPitch = minecraft.player.getXRot();
            if (FLYING) {
                String error = prepareRoute(minecraft);
                if (error != null) {
                    failRoute(minecraft, error);
                    return;
                }
                // A screen can restart the warmup. Every attempt has to look and fly the same way.
                initialYaw = routeYaw;
                initialPitch = routePitch;
            }
            return;
        }
        long elapsed = now - start;
        if (FLYING) {
            String error = followRoute(minecraft, elapsed);
            if (error != null) {
                failRoute(minecraft, error);
                return;
            }
        }
        // amethyst.capture.camera=front or back: a third-person view, to compare entities with other renderers.
        String camera = System.getProperty("amethyst.capture.camera");
        if (camera != null) {
            var type = camera.equals("front") ? CameraType.THIRD_PERSON_FRONT
                : camera.equals("back") ? CameraType.THIRD_PERSON_BACK
                : CameraType.FIRST_PERSON;
            if (minecraft.options.getCameraType() != type) minecraft.options.setCameraType(type);
        }
        // Own the camera in every run so stray mouse input cannot change the measured scene.
        float yaw = initialYaw + (float) (elapsed * 1.0e-9 * PAN_DEGREES_PER_SECOND % 360.0);
        minecraft.player.setYRot(yaw);
        minecraft.player.setYHeadRot(yaw);
        minecraft.player.setXRot(initialPitch);
        minecraft.player.xRotO = initialPitch;
        if (PAN_DEGREES_PER_SECOND == 0) {
            minecraft.player.yRotO = yaw;
        }
        if (shotsTaken < SHOTS_AT.length && elapsed >= SHOTS_AT[shotsTaken] * 1.0e9) {
            Screenshot.grab(minecraft, false);
            shotsTaken++;
        }
        if (elapsed >= WARMUP && !screenshot && Boolean.getBoolean("amethyst.capture.screenshot")) {
            screenshot = ++screenshots >= SCREENSHOTS;
            Screenshot.grab(minecraft, false);
        }
        if (elapsed >= WARMUP && previous >= start + WARMUP) {
            if (count == frames.length) {
                frames = Arrays.copyOf(frames, frames.length * 2);
                collections = Arrays.copyOf(collections, frames.length);
                ticks = Arrays.copyOf(ticks, frames.length);
                rebuilds = Arrays.copyOf(rebuilds, frames.length);
            }
            frames[count] = now - previous;
            collections[count] = (int) (collectionCount - previousCollections);
            ticks[count] = tick == previousTick ? 0 : 1;
            rebuilds[count] = (int) (rebuildCount - previousRebuilds);
            count++;
        }
        previous = now;
        previousCollections = collectionCount;
        previousTick = tick;
        previousRebuilds = rebuildCount;
        if (elapsed >= WARMUP + DURATION) {
            if (FLYING) {
                // The server lags the client by a tick or two, but must have arrived by the end.
                if (!(serverEndOffset <= endTolerance(FLY_SPEED))) {
                    routeError = "the server player ended " + serverEndOffset + " blocks from the route";
                } else {
                    routeValid = true;
                }
            }
            finish(minecraft);
        }
    }

    private static void finish(Minecraft minecraft) {
        written = true;
        save(minecraft);
        if (Boolean.getBoolean("amethyst.capture.exit")) {
            minecraft.stop();
        }
    }

    private static void failRoute(Minecraft minecraft, String error) {
        routeError = error;
        LoggerFactory.getLogger("Amethyst Frame Capture").error("Invalid route: {}", error);
        finish(minecraft);
    }

    /** Rejects remote, published and original worlds, then asks the server for spectator mode once. */
    private static String prepareRoute(Minecraft minecraft) {
        if (!(FLY_SPEED > 0.0 && FLY_SPEED <= MAX_FLY_SPEED)) {
            return "the speed must be a number above 0 and at most " + MAX_FLY_SPEED;
        }
        var server = minecraft.getSingleplayerServer();
        if (!opened || !minecraft.hasSingleplayerServer() || minecraft.isMultiplayerServer() || server == null) {
            return "the player is only moved in a singleplayer world opened by this harness";
        }
        if (!Files.isRegularFile(server.getWorldPath(LevelResource.ROOT).resolve(COPY_MARKER))) {
            return "the world is not a copy made by benchmark.ps1";
        }
        if (routePrepared) {
            return minecraft.level == routeLevel && minecraft.player == routePlayer ? null : "the player or dimension changed";
        }
        var player = minecraft.player;
        if (player.isPassenger()) {
            return "the saved player is riding an entity";
        }
        routePrepared = true;
        routeLevel = minecraft.level;
        routePlayer = player;
        originX = player.getX();
        originY = player.getY();
        originZ = player.getZ();
        routeYaw = player.getYRot();
        routePitch = player.getXRot();
        var id = player.getUUID();
        server.execute(() -> enterSpectator(server, id));
        return null;
    }

    /**
     * Runs on the server thread. Player.tick derives noPhysics from spectator mode on both sides, so neither side
     * collides, falls or takes damage, and the server has no reason to send the player back.
     */
    private static void enterSpectator(MinecraftServer server, UUID id) {
        var player = server.getPlayerList().getPlayer(id);
        if (player == null) {
            routeServerError = "the server has no matching player";
        } else if (!player.level().getGameRules().get(GameRules.SPECTATORS_GENERATE_CHUNKS)) {
            routeServerError = "the world's spectators-generate-chunks game rule is off";
        } else {
            player.setGameMode(GameType.SPECTATOR);
            routeServerPlayer = player;
        }
    }

    /**
     * Holds the origin during warmup and follows the route afterwards. Movement packets are left to the normal
     * client tick: the server disconnects a client that sends two positions in one tick.
     */
    private static String followRoute(Minecraft minecraft, long elapsed) {
        var player = minecraft.player;
        if (!minecraft.hasSingleplayerServer() || minecraft.isMultiplayerServer()) {
            return "the world is no longer a private singleplayer world";
        }
        if (minecraft.level != routeLevel || player != routePlayer) {
            return "the player or dimension changed";
        }
        if (routeServerError != null) {
            return routeServerError;
        }
        if (minecraft.getCameraEntity() != player) {
            return "the camera left the player";
        }
        var serverPlayer = routeServerPlayer;
        boolean ready = serverPlayer != null && serverPlayer.isSpectator() && serverPlayer.noPhysics
            && player.isSpectator() && player.noPhysics && !player.isPassenger();
        if (elapsed < WARMUP) {
            if (player.isSpectator() && !player.isPassenger()) {
                movePlayer(player, originX, originZ);
            }
            return null;
        }
        if (!ready || serverPlayer.isRemoved() || !routeApplied) {
            return "spectator mode was not active for the whole route";
        }
        double clientOffset = distance(player.getX() - appliedX, player.getY() - originY, player.getZ() - appliedZ);
        if (!routeStarted) {
            var position = serverPlayer.position();
            if (clientOffset > CORRECTION_DISTANCE
                    || distance(position.x - originX, position.y - originY, position.z - originZ) > CORRECTION_DISTANCE) {
                return "the player was not at the start of the route after warmup";
            }
            routeStarted = true;
        }
        clientEndOffset = clientOffset;
        maxClientOffset = Math.max(maxClientOffset, clientOffset);
        if (clientOffset > CORRECTION_DISTANCE) {
            // Fighting a correction would leave the client and server loading different chunks.
            return "the player was moved " + clientOffset + " blocks off the route";
        }
        double distance = routeDistance(elapsed, WARMUP, DURATION, FLY_SPEED);
        double x = routeX(originX, routeYaw, distance);
        double z = routeZ(originZ, routeYaw, distance);
        // Vec3 is immutable, so this unsynchronised read may be slightly old but never mixes two positions.
        var position = serverPlayer.position();
        serverEndOffset = distance(position.x - x, position.y - originY, position.z - z);
        maxServerOffset = Math.max(maxServerOffset, serverEndOffset);
        if (serverEndOffset > routeTolerance(FLY_SPEED)) {
            return "the server player was " + serverEndOffset + " blocks from the route";
        }
        movePlayer(player, x, z);
        return null;
    }

    /** Matching old positions stop the camera from interpolating between ticks; its position is the route's. */
    private static void movePlayer(LocalPlayer player, double x, double z) {
        player.setDeltaMovement(Vec3.ZERO);
        player.setPos(x, originY, z);
        player.xo = player.xOld = x;
        player.yo = player.yOld = originY;
        player.zo = player.zOld = z;
        appliedX = x;
        appliedZ = z;
        routeApplied = true;
    }

    static double parseSpeed(String value) {
        if (value == null || value.isBlank()) {
            return 0.0;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            return Double.NaN;
        }
    }

    /** Distance depends only on elapsed time, and none is travelled during warmup. */
    static double routeDistance(long elapsed, long warmup, long duration, double speed) {
        return Math.clamp(elapsed - warmup, 0L, duration) * 1.0e-9 * speed;
    }

    static double routeX(double origin, float yaw, double distance) {
        return origin - Math.sin(Math.toRadians(yaw)) * distance;
    }

    static double routeZ(double origin, float yaw, double distance) {
        return origin + Math.cos(Math.toRadians(yaw)) * distance;
    }

    /** Allows half a second of server lag at the end. */
    static double endTolerance(double speed) {
        return 2.0 + speed * 0.5;
    }

    /** Allows a two-second server stall while chunks generate. */
    static double routeTolerance(double speed) {
        return 2.0 + speed * 2.0;
    }

    static double distance(double x, double y, double z) {
        return Math.sqrt(x * x + y * y + z * z);
    }

    private static long collectionCount() {
        long total = 0;
        for (var collector : COLLECTORS) {
            total += Math.max(0, collector.getCollectionCount());
        }
        return total;
    }

    private static long rebuildCount() {
        if (REBUILDS == null) {
            return 0;
        }
        try {
            return (long) REBUILDS.invokeExact();
        } catch (Throwable exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static MethodHandle findRebuildCounter() {
        if (!ENABLED) {
            return null;
        }
        try {
            var batches = Class.forName("dev.voidclient.amethyst.TerrainBatches", false,
                FrameCapture.class.getClassLoader());
            return MethodHandles.publicLookup().unreflect(batches.getMethod("rebuilds"));
        } catch (ReflectiveOperationException | LinkageError exception) {
            return null;
        }
    }

    private static void save(Minecraft minecraft) {
        var logger = LoggerFactory.getLogger("Amethyst Frame Capture");
        Path output = Path.of(OUTPUT).toAbsolutePath();
        var device = RenderSystem.getDevice().getDeviceInfo();
        var data = new StringBuilder();
        data.append("# backend=").append(device.backendName()).append('\n');
        data.append("# resolution=").append(minecraft.getWindow().getWidth()).append('x')
            .append(minecraft.getWindow().getHeight()).append('\n');
        data.append("# render_distance=").append(minecraft.options.getEffectiveRenderDistance()).append('\n');
        data.append("# camera=").append(initialYaw).append(',').append(initialPitch).append('\n');
        data.append("# pan_degrees_per_second=").append(PAN_DEGREES_PER_SECOND).append('\n');
        if (FLYING) {
            double length = routeDistance(WARMUP + DURATION, WARMUP, DURATION, FLY_SPEED);
            data.append("# fly_blocks_per_second=").append(FLY_SPEED).append('\n');
            data.append("# route_start=").append(originX).append(',').append(originY).append(',').append(originZ).append('\n');
            data.append("# route_yaw=").append(routeYaw).append('\n');
            data.append("# route_end=").append(routeX(originX, routeYaw, length)).append(',').append(originY).append(',')
                .append(routeZ(originZ, routeYaw, length)).append('\n');
            // The client offset is how far it strayed between frames; the server offset is from the intended position.
            data.append("# route_client_end_offset=").append(clientEndOffset).append('\n');
            data.append("# route_client_max_offset=").append(maxClientOffset).append('\n');
            data.append("# route_server_end_offset=").append(serverEndOffset).append('\n');
            data.append("# route_server_max_offset=").append(maxServerOffset).append('\n');
            data.append("# route_valid=").append(routeValid).append('\n');
            if (routeError != null) {
                data.append("# route_error=").append(routeError).append('\n');
            }
        }
        if (FabricLoader.getInstance().isModLoaded("amethyst_renderer")) {
            try {
                // Reflection keeps the capture-only JAR usable with older releases and Sodium.
                var packs = Class.forName("dev.voidclient.amethyst.ShaderPacks");
                data.append("# shader_pack=").append(packs.getMethod("selected").invoke(null)).append('\n');
                data.append("# shader_status=").append(packs.getMethod("status").invoke(null)).append('\n');
                var runtime = Class.forName("dev.voidclient.upscale.WorldUpscaler");
                var config = Class.forName("dev.voidclient.upscale.UpscalerConfig");
                var reflex = Class.forName("dev.voidclient.upscale.Reflex");
                boolean active = (boolean) runtime.getMethod("isActive").invoke(null);
                data.append("# upscaler_active=").append(active).append('\n');
                data.append("# upscaler=").append(active ? config.getField("upscaler").get(null) : "Native").append('\n');
                data.append("# latency=").append(reflex.getMethod("statusLine").invoke(null)).append('\n');
                data.append("# frame_generator=").append(runtime.getMethod("runningFrameGen").invoke(null)).append('\n');
                data.append("# frame_rates=").append(runtime.getMethod("frameRates").invoke(null)).append('\n');
            } catch (ClassNotFoundException ignored) {
                // Releases before Alpha 16 do not bundle a renderer.
            } catch (ReflectiveOperationException | LinkageError exception) {
                logger.warn("Could not read upscaler status", exception);
            }
        }
        if (Boolean.getBoolean("amethyst.gpuTimings")) {
            try {
                data.append("# gpu=").append(Class.forName("dev.voidclient.amethyst.GpuTimings", false,
                    FrameCapture.class.getClassLoader()).getMethod("debugLine").invoke(null)).append('\n');
            } catch (ReflectiveOperationException | LinkageError exception) {
                logger.warn("Could not read GPU timings", exception);
            }
        }
        data.append("# rebuilds_recorded=").append(REBUILDS != null).append('\n');
        data.append("frame,nanoseconds,gc,tick,rebuilds\n");
        for (int i = 0; i < count; i++) {
            data.append(i + 1).append(',').append(frames[i]).append(',').append(collections[i])
                .append(',').append(ticks[i]).append(',').append(rebuilds[i]).append('\n');
        }
        try {
            Files.createDirectories(output.getParent());
            Files.writeString(output, data);
            logger.info("Saved {} frame intervals to {}", count, output);
        } catch (IOException exception) {
            logger.error("Could not save frame intervals to {}", output, exception);
        }
    }
}
