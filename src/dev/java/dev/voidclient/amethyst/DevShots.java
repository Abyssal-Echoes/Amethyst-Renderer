package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.voidclient.upscale.Reflex;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.LoggerFactory;

/**
 * For development only: saves screenshots from the game's own framebuffer a set number of seconds after joining
 * a world, logs the F3 lines with them, and can hold the camera still and quit afterwards. Off unless
 * {@code -Damethyst.debug.shots=40,80} is given.
 */
public final class DevShots {
    private static final double[] SHOTS = parse(System.getProperty("amethyst.debug.shots"));
    /** The camera's yaw and pitch, held, and optionally how fast it turns, in degrees a second, and in steps of how many seconds. */
    private static final double[] VIEW = parse(System.getProperty("amethyst.debug.view"));
    /** Flies the player forward at this many blocks a second, level, from 5 seconds after joining. */
    private static final double WALK = Double.parseDouble(System.getProperty("amethyst.debug.walk", "0"));
    private static Vec3 walkStart;
    private static final double EXIT = Double.parseDouble(System.getProperty("amethyst.debug.exitAfter", "0"));
    /** {@code PAGE@seconds}: opens the Amethyst settings screen on that page at that time. */
    private static final String SCREEN = System.getProperty("amethyst.debug.screen", "");
    /** Server commands run once, 3 seconds after joining or at commandsAt, separated by ";", such as summoning mobs. */
    private static final String COMMANDS = System.getProperty("amethyst.debug.commands", "");
    private static boolean commandsRun;
    /** biome@back@height: after 2 seconds, fly to the closest such biome, "back" blocks behind it along the view. */
    private static final String LOCATE = System.getProperty("amethyst.debug.locate", "");
    private static boolean located;
    /** When the commands run, in seconds after joining. */
    private static final double COMMANDS_AT = Double.parseDouble(System.getProperty("amethyst.debug.commandsAt", "3"));
    /**
     * Clicks on the open screen, as {@code x:y@seconds} separated by "+", with x and y in the window's pixels as the
     * screenshots show them: a left press and release there, as the mouse would make.
     */
    private static final String CLICKS = System.getProperty("amethyst.debug.clicks", "");
    private static int clicked;
    /** Shows the F3 screen, to check what Amethyst adds to it. */
    private static final boolean DEBUG_OVERLAY = Boolean.getBoolean("amethyst.debug.f3");
    /** With -Damethyst.debug.crack=N, the block under the crosshair shows breaking stage N (0 to 9), for testing cracks. */
    private static final int CRACK = Integer.getInteger("amethyst.debug.crack", -1);
    /** With -Damethyst.debug.lookAtEndFlash, the camera turns to the End's sky flash while one shows. */
    private static final boolean LOOK_AT_FLASH = Boolean.getBoolean("amethyst.debug.lookAtEndFlash");
    /** {@code pack@seconds+pack@seconds...}: switches shader pack at those times, as the settings screen does. */
    private static final String[] SWITCHES = System.getProperty("amethyst.debug.switchPacks", "").isBlank() ? new String[0]
        : System.getProperty("amethyst.debug.switchPacks").split("\\+");
    /** Commands run four seconds after the others. */
    private static final String LATE_COMMANDS = System.getProperty("amethyst.debug.lateCommands", "");
    private static boolean lateCommandsRun;
    private static int switched;
    /** Twice a second or so, fires a rocket that is attached to the player, as when boosting an elytra. */
    private static final boolean BOOST = Boolean.getBoolean("amethyst.debug.boost");
    private static double lastBoost;
    private static final boolean ENABLED = SHOTS.length > 0 || VIEW.length > 0 || EXIT > 0;
    private static int screensOpened;
    private static boolean pressVideo;
    private static long joined;
    private static int next;
    private static boolean stopped;
    /** With {@code -Damethyst.debug.generationLog=S}, the state of distant terrain is logged every S seconds. */
    private static final long LOG_EVERY = Long.getLong("amethyst.debug.generationLog", 0L) * 1_000_000_000L;
    private static long lastLog;

    private DevShots() {}

    /** Seconds since the player joined the world, or -1 outside a world. */
    static double elapsed() {
        return joined == 0 ? -1.0 : (System.nanoTime() - joined) * 1.0e-9;
    }

    private static double[] parse(String text) {
        if (text == null || text.isBlank()) {
            return new double[0];
        }
        return Arrays.stream(text.split(",")).mapToDouble(value -> Double.parseDouble(value.trim())).toArray();
    }

    private static boolean pipelinesDumped;

    /** With -Damethyst.debug.pipelines, logs every vanilla pipeline's vertex layout once. */
    private static void dumpPipelines() {
        if (pipelinesDumped || !Boolean.getBoolean("amethyst.debug.pipelines")) {
            return;
        }
        pipelinesDumped = true;
        var log = LoggerFactory.getLogger("Amethyst Renderer");
        for (var field : RenderPipelines.class.getFields()) {
            try {
                if (field.get(null) instanceof RenderPipeline pipeline) {
                    var bindings = pipeline.getVertexFormatBindings();
                    log.info("Pipeline {} topology={} vertex={}", pipeline.getLocation(), pipeline.getPrimitiveTopology(),
                        bindings.isEmpty() ? "none" : bindings.get(0));
                }
            } catch (ReflectiveOperationException | RuntimeException exception) {
                log.info("Pipeline field {} unreadable: {}", field.getName(), exception.toString());
            }
        }
    }

    public static void tick(Minecraft minecraft) {
        if (!ENABLED || stopped) {
            return;
        }
        dumpPipelines();
        // A test run has no input; without this the game's idle limit would hold it at 30 frames a second.
        minecraft.getFramerateLimitTracker().onInputReceived();
        var player = minecraft.player;
        if (player == null || minecraft.level == null) {
            joined = 0;
            return;
        }
        long now = System.nanoTime();
        if (joined == 0) {
            joined = now;
        }
        double elapsed = (now - joined) * 1.0e-9;
        GenerationBenchmark.tick(minecraft, elapsed);
        if (Tour.tick(minecraft, elapsed)) {
            stopped = true;
            minecraft.stop();
            return;
        }
        if (LOG_EVERY > 0 && now - lastLog >= LOG_EVERY) {
            lastLog = now;
            var background = HorizonRenderer.background();
            LoggerFactory.getLogger("Amethyst Dev Shots").info("{} | {} | fps {}",
                background == null ? "" : background.debugLine(), HorizonRenderer.debugLine(), minecraft.getFps());
        }
        while (switched < SWITCHES.length) {
            String[] parts = SWITCHES[switched].split("@");
            if (elapsed < Double.parseDouble(parts[1])) {
                break;
            }
            switched++;
            ShaderPacks.select(parts[0].equals("none") ? null : parts[0]);
            LoggerFactory.getLogger("Amethyst Renderer").info("DevShots: switched to pack {}", parts[0]);
        }
        if (VIEW.length >= 2) {
            float yaw = (float) (VIEW[0] + (VIEW.length >= 3 ? VIEW[2] * (VIEW.length >= 4 ? Math.floor(elapsed / VIEW[3]) * VIEW[3] : elapsed) : 0.0));
            player.setYRot(yaw);
            player.setYHeadRot(yaw);
            player.setXRot((float) VIEW[1]);
        }
        if (WALK != 0.0 && elapsed >= 5.0) {
            // Moved every frame from where it started, so the motion is smooth at any frame rate.
            if (walkStart == null) {
                walkStart = player.position();
                player.getAbilities().flying = true;
            }
            // walkYaw moves in another direction than the view, such as sideways.
            double yaw = Math.toRadians(Double.parseDouble(System.getProperty("amethyst.debug.walkYaw",
                String.valueOf(VIEW.length >= 1 ? VIEW[0] : player.getYRot()))));
            double distance = WALK * (elapsed - 5.0);
            player.setDeltaMovement(Vec3.ZERO);
            player.setPos(walkStart.x - Math.sin(yaw) * distance, walkStart.y, walkStart.z + Math.cos(yaw) * distance);
        }
        var flash = minecraft.level.endFlashState();
        if (LOOK_AT_FLASH && flash != null && flash.getIntensity(1.0F) > 0.0F) {
            var direction = new Quaternionf()
                .rotationY((float) Math.toRadians(180.0F - flash.getYAngle()))
                .rotateX((float) Math.toRadians(-90.0F - flash.getXAngle()))
                .transform(new Vector3f(0.0F, 1.0F, 0.0F));
            float yaw = (float) Math.toDegrees(Math.atan2(-direction.x, direction.z));
            player.setYRot(yaw);
            player.setYHeadRot(yaw);
            player.setXRot((float) Math.toDegrees(-Math.asin(direction.y)));
        }
        if (CRACK >= 0 && elapsed >= 5.0
                && minecraft.hitResult instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK) {
            minecraft.level.destroyBlockProgress(-7, hit.getBlockPos(), CRACK);
        }
        if (DEBUG_OVERLAY && !minecraft.debugEntries.isOverlayVisible()) {
            minecraft.debugEntries.setOverlayVisible(true);
        }
        var server = minecraft.getSingleplayerServer();
        if (!LOCATE.isBlank()) {
            player.getAbilities().flying = true;
        }
        String camera = System.getProperty("amethyst.debug.camera", "");
        if (!camera.isBlank()) {
            var type = camera.equals("back") ? CameraType.THIRD_PERSON_BACK
                : camera.equals("front") ? CameraType.THIRD_PERSON_FRONT
                : CameraType.FIRST_PERSON;
            if (minecraft.options.getCameraType() != type) minecraft.options.setCameraType(type);
        }
        if (!located && !LOCATE.isBlank() && elapsed >= 2.0 && server != null) {
            located = true;
            String[] parts = LOCATE.split("@");
            double back = parts.length > 1 ? Double.parseDouble(parts[1]) : 0;
            double up = parts.length > 2 ? Double.parseDouble(parts[2]) : 40;
            double yaw = Math.toRadians(VIEW.length >= 1 ? VIEW[0] : player.getYRot());
            var origin = player.blockPosition();
            server.execute(() -> {
                var level = server.overworld();
                var id = Identifier.parse(parts[0]);
                var found = level.findClosestBiome3d(holder -> holder.is(id), origin, 12800, 32, 64);
                var log = LoggerFactory.getLogger("Amethyst Renderer");
                if (found == null) {
                    log.info("DevShots: no {} found", parts[0]);
                    return;
                }
                var at = found.getFirst();
                double x = at.getX() + Math.sin(yaw) * back, z = at.getZ() - Math.cos(yaw) * back;
                log.info("DevShots: {} at {} {}, camera at {} {}", parts[0], at.getX(), at.getZ(), (int) x, (int) z);
                var source = server.createCommandSourceStack().withSuppressedOutput();
                server.getCommands().performPrefixedCommand(source, String.format(Locale.ROOT,
                    "tp @p %.1f %.1f %.1f", x, level.getSeaLevel() + up, z));
            });
        }
        if (Boolean.getBoolean("amethyst.debug.glide") && server != null && elapsed >= COMMANDS_AT + 5.0
                && !player.isFallFlying()) {
            player.getAbilities().flying = false;
            player.startFallFlying();
            server.execute(() -> server.getPlayerList().getPlayers().forEach(owner -> {
                owner.getAbilities().flying = false;
                owner.startFallFlying();
            }));
        }
        if (BOOST && server != null && elapsed >= 4.0 && elapsed - lastBoost >= 0.4) {
            lastBoost = elapsed;
            server.execute(() -> {
                for (var owner : server.getPlayerList().getPlayers()) {
                    var level = server.overworld();
                    level.addFreshEntity(new FireworkRocketEntity(level, new ItemStack(Items.FIREWORK_ROCKET), owner));
                }
            });
        }
        if (!lateCommandsRun && !LATE_COMMANDS.isBlank() && elapsed >= COMMANDS_AT + 4.0 && server != null) {
            // Once the chunks the first commands teleported to are there.
            lateCommandsRun = true;
            server.execute(() -> {
                var source = server.createCommandSourceStack().withSuppressedOutput();
                for (var command : LATE_COMMANDS.split(";")) {
                    server.getCommands().performPrefixedCommand(source, command.trim());
                }
            });
        }
        if (!commandsRun && !COMMANDS.isBlank() && elapsed >= COMMANDS_AT && server != null) {
            commandsRun = true;
            var position = player.position();
            server.execute(() -> {
                var source = server.createCommandSourceStack().withPosition(position).withSuppressedOutput();
                for (var command : COMMANDS.split(";")) {
                    if (!command.isBlank()) {
                        server.getCommands().performPrefixedCommand(source, command.trim());
                    }
                }
            });
        }
        // Screens to open, as page@seconds separated by "+". VIDEO presses Video Settings on the Options screen.
        String[] screens = SCREEN.isBlank() ? new String[0] : SCREEN.split("\\+");
        if (pressVideo && minecraft.gui.screen() instanceof OptionsScreen options) {
            pressVideo = false;
            String label = Component.translatable("options.video").getString();
            for (var child : options.children()) {
                if (child instanceof AbstractButton button
                        && button.getMessage().getString().equals(label)) {
                    button.onPress(new KeyEvent(
                        InputConstants.KEY_RETURN, 0, 0));
                }
            }
        }
        if (screensOpened < screens.length && screens[screensOpened].contains("@")) {
            String entry = screens[screensOpened];
            if (elapsed >= Double.parseDouble(entry.substring(entry.indexOf('@') + 1))) {
                screensOpened++;
                String name = entry.substring(0, entry.indexOf('@'));
                if (name.equals("SWITCHER")) {
                    minecraft.gui.setScreen(new ShaderSwitcher(null));
                } else if (name.equals("VIDEO")) {
                    minecraft.gui.setScreen(new OptionsScreen(null,
                        minecraft.options));
                    pressVideo = true;
                } else {
                    minecraft.gui.setScreen(AmethystSettingsScreen.onPage(null, name));
                }
            }
        }
        String[] clicks = CLICKS.isBlank() ? new String[0] : CLICKS.split("\\+");
        if (clicked < clicks.length && elapsed >= Double.parseDouble(clicks[clicked].substring(
                clicks[clicked].indexOf('@') + 1))) {
            String[] at = clicks[clicked].substring(0, clicks[clicked].indexOf('@')).split(":");
            clicked++;
            var screen = minecraft.gui.screen();
            if (screen != null) {
                var window = minecraft.getWindow();
                double x = Double.parseDouble(at[0]) * window.getGuiScaledWidth() / window.getWidth();
                double y = Double.parseDouble(at[1]) * window.getGuiScaledHeight() / window.getHeight();
                var button = new MouseButtonInfo(
                    InputConstants.MOUSE_BUTTON_LEFT, 0);
                var event = new MouseButtonEvent(x, y, button);
                screen.mouseMoved(x, y);
                boolean handled = screen.mouseClicked(event, false);
                screen.mouseReleased(event);
                LoggerFactory.getLogger("Amethyst Dev Shots").info("Click {} at {}, {} on {}: {}", clicked,
                    Math.round(x), Math.round(y), screen.getClass().getSimpleName(), handled ? "handled" : "ignored");
            }
        }
        if (next < SHOTS.length && elapsed >= SHOTS[next]) {
            next++;
            Screenshot.grab(minecraft, false);
            var log = LoggerFactory.getLogger("Amethyst Dev Shots");
            log.info("Shot {} at {} s: {} fps | {} | {} | {}", next, Math.round(elapsed), minecraft.getFps(),
                TerrainBatches.debugLine(), HorizonRenderer.debugLine(), GpuTimings.debugLine());
            log.info("World: {} | Frames: {} | {} | Pack: {} | entity draws {}", DlssProfiles.running(),
                DlssProfiles.frames(), Reflex.statusLine(), ShaderPacks.status(),
                EntityDraws.LEVEL.size());
        }
        if (EXIT > 0 && elapsed >= EXIT) {
            stopped = true;
            minecraft.stop();
        }
    }
}
