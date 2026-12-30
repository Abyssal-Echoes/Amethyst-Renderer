package dev.voidclient.amethyst;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.IntPredicate;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Settings that can differ between worlds. A dimension inherits each setting from its save or server, which
 * inherits from the defaults for every world. Anything not set anywhere uses the setting's fallback.
 */
public final class GraphicsProfiles {
    private static final Logger LOGGER = LoggerFactory.getLogger("Amethyst Renderer");
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("amethyst-renderer.json");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /** The profile key that every world inherits from. */
    public static final String DEFAULTS = "default";
    private static final State STATE = read();
    private static boolean continuingJoin;
    private static volatile long lastSaved;
    private static volatile int terrainLimit;
    private static volatile int horizonDistance;
    /** Farther than this, in chunks, distant terrain is no longer made of blocks. */
    static final int MAX_VOXELS = 2048;
    /** Reaches the edge of the world from anywhere near its middle, in chunks. */
    static final int WHOLE_WORLD = 2_000_000;

    private static final class State {
        boolean suppressOpenGlWarning;
        /** Null means on. Applies after a restart. */
        Boolean hiddenFaceCulling;
        /** Null means Fast. Applies on the next resource reload. */
        String textureSampling;
        int surfaceDetail = 1;
        /** Draw the settings as cards instead of as a plain list with values on the right. */
        boolean modernMenu;
        boolean distantTrees = true;
        /** Ask servers for distant terrain. Null, as in older files, means on. */
        Boolean serverTerrain;
        /** Decorate new chunks in parallel. Null, as in older files, means on. */
        Boolean parallelGeneration;
        Map<String, Integer> terrainLimits = new HashMap<>();
        Map<String, Integer> horizonDistances = new HashMap<>();
        Map<String, Integer> dlssModes = new HashMap<>();
        Map<String, Integer> upscaleQuality = new HashMap<>();
        Map<String, Integer> frameGeneration = new HashMap<>();
        Map<String, Integer> reflex = new HashMap<>();
        /** Older versions: saves that opted in to generation, which is now on by default. */
        Set<String> generateDistantTerrain = new HashSet<>();
        /** Saves that turned generation of distant terrain off. */
        Set<String> skipDistantTerrain = new HashSet<>();
        /** Saves whose distant chunks are generated for real, which makes them larger for good. */
        Set<String> fullGeneration = new HashSet<>();
    }

    /** A setting that each profile can choose or inherit. */
    public enum Setting {
        /** The most chunks of normal terrain to draw. Zero means no limit. */
        RENDER_LIMIT(state -> state.terrainLimits, value -> value == 0 || value >= 2 && value <= 32),
        /** The radius of distant terrain in chunks, in steps of 16, up to the whole world. Zero means off. */
        DISTANT_TERRAIN(state -> state.horizonDistances, value -> value >= 0 && value <= WHOLE_WORLD && value % 16 == 0),
        /** Preserve the old Native and DLSS indices for existing profiles. */
        UPSCALING(state -> state.dlssModes, value -> value >= 0 && value <= 3),
        UPSCALE_QUALITY(state -> state.upscaleQuality, value -> value >= 0 && value <= 3),
        FRAME_GENERATION(state -> state.frameGeneration, value -> value >= 0 && value <= 2),
        REFLEX(state -> state.reflex, value -> value >= 0 && value <= 2);

        private final Function<State, Map<String, Integer>> values;
        private final IntPredicate valid;

        Setting(Function<State, Map<String, Integer>> values, IntPredicate valid) {
            this.values = values;
            this.valid = valid;
        }

        public boolean valid(int value) {
            return valid.test(value);
        }

        private Map<String, Integer> in(State state) {
            return values.apply(state);
        }
    }

    /** The keys of the world and dimension being played. */
    public record Profile(String world, String dimension) {
        public boolean singleplayer() {
            return world.startsWith("save:");
        }
    }

    public static boolean skipJoinWarning() {
        return continuingJoin || STATE.suppressOpenGlWarning;
    }

    public static boolean openGlWarning() {
        return !STATE.suppressOpenGlWarning;
    }

    public static void setOpenGlWarning(boolean shown) {
        STATE.suppressOpenGlWarning = !shown;
        save();
    }

    public static void continueJoin(Runnable action) {
        continuingJoin = true;
        try {
            action.run();
        } finally {
            continuingJoin = false;
        }
    }

    public static void dismissOpenGlWarning() {
        setOpenGlWarning(false);
    }

    /** Whether opaque faces that point away from the camera are skipped. Read once at startup. */
    public static boolean hiddenFaceCulling() {
        return STATE.hiddenFaceCulling == null || STATE.hiddenFaceCulling;
    }

    public static void setHiddenFaceCulling(boolean enabled) {
        STATE.hiddenFaceCulling = enabled ? null : Boolean.FALSE;
        save();
    }

    /** The configured texture sampling mode. */
    public static String textureSampling() {
        return STATE.textureSampling == null ? "fast" : STATE.textureSampling;
    }

    public static void setTextureSampling(String mode) {
        STATE.textureSampling = "fast".equals(mode) ? null : mode;
        save();
    }

    static boolean legacyMenu() {
        return !STATE.modernMenu;
    }

    static void legacyMenu(boolean enabled) {
        STATE.modernMenu = !enabled;
        save();
    }

    static int surfaceDetail() {
        return Math.clamp(STATE.surfaceDetail, 0, 2);
    }

    static void surfaceDetail(int detail) {
        STATE.surfaceDetail = Math.clamp(detail, 0, 2);
        save();
    }

    static boolean distantTrees() {
        return STATE.distantTrees;
    }

    static void distantTrees(boolean enabled) {
        STATE.distantTrees = enabled;
        save();
    }

    /** Whether to ask servers for distant terrain. */
    static boolean serverTerrain() {
        return STATE.serverTerrain == null || STATE.serverTerrain;
    }

    static void serverTerrain(boolean enabled) {
        STATE.serverTerrain = enabled;
        save();
    }

    /** Whether new chunks are decorated in parallel, in every world. */
    public static boolean parallelGeneration() {
        return STATE.parallelGeneration == null || STATE.parallelGeneration;
    }

    static void parallelGeneration(boolean enabled) {
        STATE.parallelGeneration = enabled;
        save();
    }


    public static String worldKey(Minecraft minecraft) {
        var integrated = minecraft.getSingleplayerServer();
        if (integrated != null) {
            return "save:" + integrated.getWorldPath(LevelResource.ROOT).normalize().getFileName();
        }
        var server = minecraft.getCurrentServer();
        return server == null ? null : "server:" + server.ip.trim().toLowerCase(Locale.ROOT);
    }

    public static Profile active(Minecraft minecraft) {
        if (minecraft.level == null) {
            return null;
        }
        String world = worldKey(minecraft);
        if (world == null) {
            return null;
        }
        return new Profile(world, world + "|" + minecraft.level.dimension().identifier());
    }

    /** The dimension last played in this session, whose settings menus assume for what comes next. */
    private static volatile String lastDimension;

    /**
     * Whether distant terrain will be on: in a world, its setting; in menus, the last world's this session, or the
     * defaults. Shader packs are built for one or the other, so a pack loaded in the menu must guess the same.
     */
    public static boolean expectsDistantTerrain(Minecraft minecraft) {
        if (!TerrainBatches.isVulkan()) return false;
        // As in HorizonRenderer: none under a ceiling. MakeUp leaves its Nether sky unfogged where it expects some.
        if (minecraft.level != null && minecraft.level.dimensionType().hasCeiling()) return false;
        var profile = active(minecraft);
        if (profile != null) return resolve(Setting.DISTANT_TERRAIN, profile) > 0;
        // While a world opens its settings can be unknown for a moment; that must not throw away a pack loading.
        String last = lastDimension;
        return inherited(Setting.DISTANT_TERRAIN, last == null ? DEFAULTS : last) > 0;
    }

    public static void update(Minecraft minecraft) {
        var profile = active(minecraft);
        if (profile != null) lastDimension = profile.dimension();
        if (profile == null || !TerrainBatches.isVulkan()) {
            terrainLimit = 0;
            horizonDistance = 0;
            DlssProfiles.apply(0, 0, 0, 0);
            return;
        }
        terrainLimit = resolve(Setting.RENDER_LIMIT, profile);
        horizonDistance = resolve(Setting.DISTANT_TERRAIN, profile);
        DlssProfiles.apply(resolve(Setting.UPSCALING, profile), resolve(Setting.UPSCALE_QUALITY, profile),
            resolve(Setting.FRAME_GENERATION, profile), resolve(Setting.REFLEX, profile));
    }

    public static int terrainLimit() {
        return terrainLimit;
    }

    /** How far terrain made of blocks is drawn, in chunks. */
    public static int horizonDistance() {
        return Math.min(horizonDistance, MAX_VOXELS);
    }

    /** How far any terrain is drawn, in chunks: past {@link #horizonDistance} only its shape. */
    public static int farDistance() {
        return horizonDistance;
    }

    /** The value chosen for exactly this key, or null if it inherits. */
    public static Integer configured(Setting setting, String key) {
        return setting.in(STATE).get(key);
    }

    /** Chooses a value for a key, or makes it inherit again with null. The defaults cannot inherit. */
    public static void set(Setting setting, String key, Integer value) {
        if (key == null || Objects.equals(setting.in(STATE).get(key), value)) {
            return;
        }
        if (value == null && !DEFAULTS.equals(key)) {
            setting.in(STATE).remove(key);
        } else if (value != null && setting.valid(value)) {
            setting.in(STATE).put(key, value);
        } else {
            return;
        }
        update(Minecraft.getInstance());
        save();
    }

    /** The value a key would use, following its chain of profiles. A dimension key contains its world key. */
    public static int inherited(Setting setting, String key) {
        return Chain.inherited(setting.in(STATE), key);
    }

    /** Kept apart from the saved state, so it can be tested without Fabric Loader. */
    static final class Chain {
        private Chain() {}

        /** Dimension, then world, then {@link #DEFAULTS}, then zero. */
        static int inherited(Map<String, Integer> values, String key) {
            while (key != null && !DEFAULTS.equals(key)) {
                Integer own = values.get(key);
                if (own != null) {
                    return own;
                }
                int dimension = key.lastIndexOf('|');
                key = dimension < 0 ? DEFAULTS : key.substring(0, dimension);
            }
            return values.getOrDefault(DEFAULTS, 0);
        }
    }

    public static int resolve(Setting setting, Profile profile) {
        return inherited(setting, profile.dimension());
    }

    /** When settings were last written, from {@link System#nanoTime}, or zero if never in this session. */
    public static long lastSaved() {
        return lastSaved;
    }

    /** Every save and server that has its own settings, sorted. */
    public static List<String> worlds() {
        var worlds = new TreeSet<String>();
        for (var setting : Setting.values()) {
            for (String key : setting.in(STATE).keySet()) {
                if (!DEFAULTS.equals(key)) {
                    int dimension = key.lastIndexOf('|');
                    worlds.add(dimension < 0 ? key : key.substring(0, dimension));
                }
            }
        }
        worlds.addAll(STATE.skipDistantTerrain);
        worlds.addAll(STATE.fullGeneration);
        return new ArrayList<>(worlds);
    }

    /** The values a world and its dimensions choose, for each setting. Dimension keys are included. */
    public static Map<String, Integer> chosen(Setting setting, String world) {
        var result = new TreeMap<String, Integer>();
        setting.in(STATE).forEach((key, value) -> {
            if (key.equals(world) || key.startsWith(world + "|")) {
                result.put(key, value);
            }
        });
        return result;
    }

    /** Removes every setting of a world and its dimensions. Its remembered terrain is kept. */
    public static void forget(String world) {
        for (var setting : Setting.values()) {
            setting.in(STATE).keySet().removeIf(key -> key.equals(world) || key.startsWith(world + "|"));
        }
        STATE.skipDistantTerrain.remove(world);
        STATE.fullGeneration.remove(world);
        update(Minecraft.getInstance());
        save();
    }

    /** Whether this save generates distant terrain around the player. On unless the save turned it off. */
    public static boolean backgroundGeneration(String world) {
        return !STATE.skipDistantTerrain.contains(world);
    }

    public static void setBackgroundGeneration(String world, boolean enabled) {
        if (enabled) {
            STATE.skipDistantTerrain.remove(world);
        } else {
            STATE.skipDistantTerrain.add(world);
        }
        save();
    }

    static boolean fullGeneration(String world) {
        return STATE.fullGeneration.contains(world);
    }

    static void setFullGeneration(String world, boolean full) {
        if (full) STATE.fullGeneration.add(world);
        else STATE.fullGeneration.remove(world);
        save();
    }

    private static State read() {
        if (Files.isRegularFile(FILE)) {
            try (var reader = Files.newBufferedReader(FILE)) {
                var state = GSON.fromJson(reader, State.class);
                if (state != null) {
                    if (state.terrainLimits == null) {
                        state.terrainLimits = new HashMap<>();
                    }
                    if (state.horizonDistances == null) {
                        state.horizonDistances = new HashMap<>();
                    }
                    if (state.dlssModes == null) {
                        state.dlssModes = new HashMap<>();
                    }
                    if (state.upscaleQuality == null) state.upscaleQuality = new HashMap<>();
                    if (state.frameGeneration == null) state.frameGeneration = new HashMap<>();
                    if (state.reflex == null) state.reflex = new HashMap<>();
                    if (state.skipDistantTerrain == null) {
                        state.skipDistantTerrain = new HashSet<>();
                    }
                    if (state.fullGeneration == null) state.fullGeneration = new HashSet<>();
                    state.generateDistantTerrain = new HashSet<>();
                    for (var setting : Setting.values()) {
                        setting.in(state).values().removeIf(value -> value == null || !setting.valid(value));
                    }
                    return state;
                }
            } catch (IOException | RuntimeException exception) {
                LOGGER.warn("Could not read {}", FILE, exception);
            }
        }
        return new State();
    }

    private static void save() {
        Path pending = FILE.resolveSibling(FILE.getFileName() + ".tmp");
        try {
            Files.createDirectories(FILE.getParent());
            Files.writeString(pending, GSON.toJson(STATE));
            Files.move(pending, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            lastSaved = System.nanoTime();
        } catch (IOException exception) {
            LOGGER.warn("Could not save {}", FILE, exception);
        }
    }
}
