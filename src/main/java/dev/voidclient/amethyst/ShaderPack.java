package dev.voidclient.amethyst;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;

/**
 * A shader pack in the layout Iris and OptiFine use: a folder or zip with a {@code shaders} folder. Programs
 * live in a folder per dimension ({@code world0} for the Overworld, picked through {@code dimension.properties}
 * when the pack has one) or in {@code shaders} itself. Amethyst runs the full-screen programs ({@code deferred*},
 * {@code composite*}, {@code final}) and the terrain G-buffer program, and draws its own shadow map. Every program
 * is run through {@link PackPreprocessor} with the standard defines first.
 */
final class ShaderPack {
    static final String BUILT_IN = "Amethyst Lumen";
    /** The terrain program and what Iris falls back to when a pack does not have it. */
    static final List<String> TERRAIN_PROGRAMS = List.of("gbuffers_terrain", "gbuffers_terrain_solid",
        "gbuffers_terrain_cutout", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic");
    private static final List<String> OTHER_WORLD_PROGRAMS = List.of();
    /** World programs read for the draws Amethyst hands to packs, with the programs Iris falls back to. */
    private static final List<String> EXTRA_PROGRAMS = List.of("gbuffers_particles", "gbuffers_particles_translucent",
        "gbuffers_skytextured", "gbuffers_beaconbeam", "gbuffers_armor_glint", "gbuffers_spidereyes", "gbuffers_block",
        "gbuffers_hand_water", "gbuffers_entities_translucent", "gbuffers_textured", "gbuffers_textured_lit",
        "gbuffers_terrain", "gbuffers_hand", "gbuffers_entities", "dh_terrain", "dh_water", "gbuffers_clouds",
        "gbuffers_damagedblock", "gbuffers_line", "gbuffers_basic");

    /**
     * A program pair after preprocessing. {@code vertex} is null when the pack has no vertex program. With a geometry program, {@code vertex} is the pack's own vertex program, which the geometry program
     * follows; {@code folded} is the vertex program with a pass-through geometry program folded in, for GPUs without
     * a geometry stage, or null when the geometry program makes or moves vertices.
     */
    record Stage(String name, String vertex, String fragment, int version, String geometry, String folded) {
        Stage(String name, String vertex, String fragment, int version) {
            this(name, vertex, fragment, version, null, null);
        }
    }

    final String name;
    final List<Stage> stages = new ArrayList<>();
    Stage terrain;
    /** The pack's program for entities: gbuffers_entities or the textured program it falls back to, or null. */
    Stage entities;
    /** The pack's program for the hand and held items, or null. */
    Stage hand;
    /** The pack's program for rain and snow, or null. */
    Stage weather;
    /** The pack's gbuffers_clouds program, or null. */
    Stage clouds;
    /** Whether the game's clouds should be hidden: clouds=off, or a cloud program that always discards. */
    boolean hidesClouds;
    /** The pack's water program, gbuffers_water, or null. */
    Stage water;
    /** The pack's block.properties after preprocessing, or null. */
    String blockProperties;
    /** The pack's entity.properties and item.properties after preprocessing, or null. */
    String entityProperties;
    String itemProperties;
    /** The pack's sky program, gbuffers_skybasic, or null. */
    Stage sky;
    /** The pack's shadow map program, or null. */
    Stage shadow;
    /**
     * With a shadow program, the program for each kind of geometry in the shadow map: shadow_solid, shadow_cutout,
     * shadow_water, shadow_entities and shadow_block, each the shadow program where the pack has none of its own.
     */
    final Map<String, Stage> shadowPrograms = new HashMap<>();
    /** Further world programs by name, as {@link #EXTRA_PROGRAMS} lists them, for those the pack has. */
    final Map<String, Stage> programs = new HashMap<>();

    /** The first of these programs the pack has, as Iris falls back from one to the next, or null. */
    Stage firstOf(String... names) {
        for (String name : names) {
            var stage = programs.get(name);
            if (stage != null) {
                return stage;
            }
        }
        return null;
    }

    // A pack with only a basic terrain shader still needs translucent geometry in its color buffers.
    boolean usesLightning;
    static boolean mayUseLightning(String source) {
        // Token-pasting macros or custom expressions may construct the reference.
        // Conservatively retain the scan for ambiguous programs.
        return source != null && (source.contains("lightningBoltPosition") || source.contains("##"));
    }

    // Only adapt absent programs. Never hide a failed compilation or resurrect a disabled effect.
    Stage waterStage() {
        return water != null || disabled.contains("gbuffers_water") || switchedOff.contains("gbuffers_water")
            ? water : terrain;
    }

    Stage distantWaterStage() {
        var stage = programs.get("dh_water");
        return stage != null || disabled.contains("dh_water") || switchedOff.contains("dh_water")
            ? stage : programs.get("dh_terrain");
    }

    final List<String> unsupported = new ArrayList<>();
    final List<String> missingIncludes = new ArrayList<>();
    /** Programs the pack turns off itself with {@code #error} for the current options. */
    final List<String> disabled = new ArrayList<>();
    String folder = "";
    /** The pack's shaders.properties after preprocessing, or null. */
    String properties;
    /** The options the pack offers and the values chosen for them. */
    PackOptions options = PackOptions.discover(Map.of());
    /** The directives of shaders.properties. */
    PackProperties directives = PackProperties.parse(null);
    /** The option macros the pack was read with, for conditions in shaders.properties. */
    Map<String, String> macros = Map.of();
    /** Programs shaders.properties turns off for the current options. */
    final List<String> switchedOff = new ArrayList<>();
    /** The files of textures the pack binds itself, by path from the shaders folder. */
    final Map<String, byte[]> textureFiles = new HashMap<>();
    /** The pack's names for options and screens, from lang/en_us.lang and the game's language. */
    final Map<String, String> lang = new HashMap<>();
    /** Full-screen programs the pack has as compute shaders, by file name. */
    final List<String> computePrograms = new ArrayList<>();
    /** A compute program after preprocessing. */
    record Compute(String name, String source, int version) {}
    /**
     * Compute programs by the pass they run before, as Iris runs them: {@code composite1.csh}, then
     * {@code composite1_a.csh} to {@code composite1_z.csh}, then the {@code composite1} fragment program. Passes of the
     * setup, begin and shadowcomp families have only compute programs here.
     */
    final Map<String, List<Compute>> computes = new LinkedHashMap<>();
    /** The pack's own prepare programs, run after the shadow map and before the world, as in Iris. */
    final List<Stage> prepareStages = new ArrayList<>();
    /** The names of the setup, begin and shadowcomp passes that have compute programs, in order. */
    final List<String> setupPasses = new ArrayList<>();
    final List<String> beginPasses = new ArrayList<>();
    final List<String> shadowcompPasses = new ArrayList<>();

    private ShaderPack(String name) {
        this.name = name;
    }

    /** Lists packs in the game's {@code shaderpacks} folder, plus the built-in one first. */
    static List<String> available(Path gameDirectory) {
        var names = new ArrayList<String>();
        names.add(BUILT_IN);
        var folder = gameDirectory.resolve("shaderpacks");
        if (Files.isDirectory(folder)) {
            try (var entries = Files.list(folder)) {
                entries.filter(path -> Files.isDirectory(path.resolve("shaders"))
                        || path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                    .map(path -> path.getFileName().toString()).sorted().forEach(names::add);
            } catch (IOException ignored) {
                // An unreadable folder simply lists no packs.
            }
        }
        return names;
    }

    /**
     * Reads a pack.
     *
     * @param dimension the dimension id, such as {@code minecraft:overworld}
     * @param defines the macros every program starts with, such as {@code MC_VERSION}
     */
    static ShaderPack load(Path gameDirectory, String name, String dimension, Map<String, String> defines)
            throws IOException {
        return load(gameDirectory, name, dimension, defines, null);
    }

    /** Where Amethyst keeps the option values chosen for a pack. */
    static Path settingsFile(Path gameDirectory, String name) {
        return gameDirectory.resolve("config").resolve("amethyst-shaderpacks")
            .resolve(Path.of(name).getFileName().toString() + ".txt");
    }

    /**
     * Reads a pack with the given option values, or with the saved ones when {@code chosen} is null. Saved values
     * are Amethyst's own, or the ones Iris or OptiFine saved next to the pack, which are read but never written.
     */
    static ShaderPack load(Path gameDirectory, String name, String dimension, Map<String, String> defines,
            Map<String, String> chosen) throws IOException {
        var pack = new ShaderPack(name);
        Path iris = gameDirectory.resolve("shaderpacks").resolve(Path.of(name).getFileName().toString() + ".txt");
        pack.chosen = chosen;
        pack.settings = new Path[] {settingsFile(gameDirectory, name), iris};
        if (BUILT_IN.equals(name)) {
            pack.read(file -> {
                try (InputStream in = ShaderPack.class.getResourceAsStream("/amethyst/shaderpack/"
                        + (file.startsWith("/") ? file.substring(1) : file))) {
                    return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }, dimension, defines);
            return pack;
        }
        var path = gameDirectory.resolve("shaderpacks").resolve(name);
        if (Files.isDirectory(path)) {
            var root = path.resolve("shaders");
            pack.read(source(root), dimension, defines);
        } else {
            try (FileSystem zip = FileSystems.newFileSystem(path)) {
                Path root = null;
                try (var walk = Files.walk(zip.getPath("/"), 3)) {
                    root = walk.filter(p -> p.getFileName() != null && p.getFileName().toString().equals("shaders")
                        && Files.isDirectory(p)).findFirst().orElse(null);
                }
                if (root == null) {
                    throw new IOException("No shaders folder in " + name);
                }
                pack.read(source(root), dimension, defines);
            }
        }
        return pack;
    }

    /** Reads a pack from any source of files, for tests and tools. */
    static ShaderPack read(String name, Source source, String dimension, Map<String, String> defines)
            throws IOException {
        var pack = new ShaderPack(name);
        pack.read(source, dimension, defines);
        return pack;
    }

    private static String read(Path root, String file) throws IOException {
        var path = root.resolve(file.startsWith("/") ? file.substring(1) : file);
        return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.ISO_8859_1) : null;
    }

    /** Same-JAR A/B switch; filesystem sources retain their original probing semantics. */
    static final boolean FAST_SOURCE = Boolean.parseBoolean(System.getProperty("amethyst.sourcePreparation", "true"));

    /** Reads a file by its path from the shaders folder. */
    interface Source extends PackPreprocessor.Source {
        default boolean exactArchive() { return false; }
        /** Every file's path from the shaders folder, such as {@code /lib/settings.glsl}; may be empty. */
        default List<String> files() throws IOException {
            return List.of();
        }
    }

    /** The files of a pack's shaders folder, in a folder or a zip. */
    static Source source(Path root) {
        return new Source() {
            public boolean exactArchive() { return "jar".equals(root.getFileSystem().provider().getScheme()); }
            @Override
            public String read(String path) throws IOException {
                return ShaderPack.read(root, path);
            }

            @Override
            public List<String> files() throws IOException {
                try (var walk = Files.walk(root, 12)) {
                    return walk.filter(Files::isRegularFile)
                        .map(file -> "/" + root.relativize(file).toString().replace('\\', '/')).toList();
                }
            }
        };
    }

    private Map<String, String> chosen;
    private Path[] settings = new Path[0];
    private static final Set<String> SOURCE_TYPES = Set.of("glsl", "fsh", "vsh", "gsh", "csh",
        "inc", "h", "hlsl", "settings");

    /** The folder of a dimension's programs: from dimension.properties, or Iris's world0/world-1/world1. */
    static String worldFolder(Source source, String dimension) throws IOException {
        String properties = source.read("/dimension.properties");
        String fallback = null;
        if (properties != null) {
            for (String line : properties.split("\\R")) {
                line = line.trim();
                if (!line.startsWith("dimension.") || !line.contains("=")) {
                    continue;
                }
                String folder = line.substring("dimension.".length(), line.indexOf('=')).trim();
                for (String id : line.substring(line.indexOf('=') + 1).trim().split("\\s+")) {
                    if (id.equals(dimension)) {
                        return folder;
                    }
                    if (id.equals("*")) {
                        fallback = folder;
                    }
                }
            }
        }
        String standard = switch (dimension) {
            case "minecraft:the_nether" -> "world-1";
            case "minecraft:the_end" -> "world1";
            case "minecraft:overworld" -> "world0";
            default -> null;
        };
        if (standard != null && source.read("/" + standard + "/final.fsh") != null
                || standard != null && source.read("/" + standard + "/composite.fsh") != null
                || standard != null && source.read("/" + standard + "/gbuffers_terrain.fsh") != null) {
            return standard;
        }
        return fallback == null ? "" : fallback;
    }

    /** What of Iris's optional features Amethyst has. A pack asks for those it can use and finds a macro for each. */
    private static final Set<String> FEATURES = Set.of("CUSTOM_IMAGES", "SSBO", "COMPUTE_SHADERS");
    private static final Pattern FEATURE_LIST = Pattern.compile(
        "(?m)^[ \\t]*iris\\.features\\.(?:optional|required)[ \\t]*=((?:[^\\r\\n\\\\]|\\\\\\r?\\n)*)");
    /** The macros of the features this pack asks for and gets. */
    Map<String, String> features = Map.of();

    /**
     * Without these, Complementary takes the game for OptiFine and shows an error in place of colored lighting, and
     * other packs leave theirs out.
     */
    static Map<String, String> features(String properties) {
        var found = new LinkedHashMap<String, String>();
        if (properties == null) return found;
        var lists = FEATURE_LIST.matcher(properties);
        while (lists.find()) {
            for (String name : lists.group(1).replace("\\", " ").trim().split("\\s+")) {
                if (FEATURES.contains(name)) found.put("IRIS_FEATURE_" + name, "");
            }
        }
        return found;
    }

    private void read(Source raw, String dimension, Map<String, String> defines) throws IOException {
        // Options first: they are found in every source file and change those files as they are read.
        var sources = new HashMap<String, String>();
        var files = raw.files();
        boolean archive = FAST_SOURCE && raw.exactArchive();
        for (var file : files) {
            String extension = file.substring(file.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            if (SOURCE_TYPES.contains(extension)) {
                String text = raw.read(file);
                if (text != null) {
                    sources.put(file, text);
                }
            }
        }
        options = PackOptions.discover(sources);
        if (chosen != null) {
            chosen.forEach(options::set);
        } else {
            options.load(settings);
        }
        // Rewriting options is independent of each stage's preprocessor macros. Keep only the
        // option-adjusted input here, never a preprocessed program, and only for this one load.
        Source source = new Source() {
            private final Map<String, String> adjusted = new HashMap<>();
            private final PackPreprocessor.LinesCache lex = archive ? new PackPreprocessor.LinesCache() : null;
            public PackPreprocessor.LinesCache lexicalCache() { return lex; }

            @Override
            public String read(String path) throws IOException {
                if (!adjusted.containsKey(path)) {
                    String discovered = sources.remove(path);
                    String input = discovered != null ? discovered : raw.read(path);
                    adjusted.put(path, options.apply(input));
                }
                return adjusted.get(path);
            }

            @Override
            public List<String> files() throws IOException {
                return raw.files();
            }
        };
        // Option values reach programs through the rewritten lines; shaders.properties and its conditions see them
        // as macros, as in Iris.
        features = features(raw.read("/shaders.properties"));
        defines = new LinkedHashMap<>(defines);
        defines.putAll(features);
        var all = new LinkedHashMap<String, String>(defines);
        all.putAll(options.macros());
        macros = all;
        folder = worldFolder(source, dimension);
        String text = source.read("/shaders.properties");
        if (text != null) {
            properties = PackPreprocessor.process(text, "/shaders.properties", source, all).text();
        }
        directives = PackProperties.parse(properties, all);
        usesLightning |= mayUseLightning(properties);
        readLang(raw);
        readTextures(raw);
        // The ZIP provider already resolves duplicates/case; its walked entries have the same lookup semantics.
        // Our walk stops at depth 12. Optimize only root and simple dimension directories; never infer absence
        // for nested, relative or unusual dimension names, non-enumerable sources, or mutable directory packs.
        boolean exact = archive && (folder.isEmpty() || folder.matches("[A-Za-z0-9_-]+"));
        Map<String,Integer> masks = exact ? new HashMap<>() : null;
        for (var file : archive ? files : raw.files()) {
            if (file.endsWith(".csh") && (file.startsWith("/" + folder + "/") || file.indexOf('/', 1) < 0)) {
                String leaf = file.substring(file.lastIndexOf('/') + 1);
                computePrograms.add(leaf);
                if (masks != null && (file.indexOf('/', 1) < 0 || file.equals("/" + folder + "/" + leaf))) {
                    String stem = leaf.substring(0, leaf.length() - 4);
                    int n = stem.length();
                    int bit = 1;
                    if (n >= 2 && stem.charAt(n - 2) == '_' && stem.charAt(n - 1) >= 'a' && stem.charAt(n - 1) <= 'z') {
                        bit = 2 << (stem.charAt(n - 1) - 'a');
                        stem = stem.substring(0, n - 2);
                    }
                    masks.merge(stem, bit, (a, b) -> a | b);
                }
            }
        }
        // Deferred programs run between the opaque world and translucent blocks in other loaders. Amethyst runs
        // them first, ahead of the composite programs, which is where most packs light the scene. A pass with only
        // compute programs is a stage with no fragment program.
        for (var family : new String[] {"setup", "begin", "shadowcomp", "prepare", "deferred", "composite"}) {
            for (int i = -1; i < 100; i++) {
                if (i == 0) {
                    continue;
                }
                String pass = i < 0 ? family : family + i;
                int mask = masks == null ? -1 : masks.getOrDefault(pass, 0);
                var passComputes = mask == 0 ? List.<Compute>of() : computes(source, pass, defines, mask);
                if (!passComputes.isEmpty()) {
                    computes.put(pass, passComputes);
                }
                boolean fragmentFamily = family.equals("prepare") || family.equals("deferred")
                    || family.equals("composite");
                var stage = fragmentFamily ? program(source, pass, defines) : null;
                if (stage == null && passComputes.isEmpty()) {
                    continue;
                }
                if (stage == null) {
                    stage = new Stage(pass, null, null, 450);
                }
                switch (family) {
                    case "setup" -> setupPasses.add(pass);
                    case "begin" -> beginPasses.add(pass);
                    case "shadowcomp" -> shadowcompPasses.add(pass);
                    case "prepare" -> prepareStages.add(stage);
                    default -> stages.add(stage);
                }
            }
        }
        var last = program(source, "final", defines);
        if (last != null) {
            stages.add(last);
        }
        for (var program : TERRAIN_PROGRAMS) {
            terrain = program(source, program, defines);
            if (terrain != null) {
                break;
            }
        }
        sky = program(source, "gbuffers_skybasic", defines);
        water = program(source, "gbuffers_water", defines);
        entities = first(source, defines, "gbuffers_entities", "gbuffers_textured_lit", "gbuffers_textured",
            "gbuffers_basic");
        hand = first(source, defines, "gbuffers_hand", "gbuffers_textured_lit", "gbuffers_textured",
            "gbuffers_basic");
        weather = first(source, defines, "gbuffers_weather", "gbuffers_textured_lit", "gbuffers_textured",
            "gbuffers_basic");
        clouds = program(source, "gbuffers_clouds", defines);
        hidesClouds = (properties != null && CLOUDS_OFF.matcher(properties).find()) || (clouds != null && alwaysDiscards(clouds.fragment()));
        String blocks = source.read("/block.properties");
        if (blocks != null) {
            blockProperties = PackPreprocessor.process(blocks, "/block.properties", source, defines).text();
        }
        String entities = source.read("/entity.properties");
        if (entities != null) {
            entityProperties = PackPreprocessor.process(entities, "/entity.properties", source, defines).text();
        }
        String items = source.read("/item.properties");
        if (items != null) {
            itemProperties = PackPreprocessor.process(items, "/item.properties", source, defines).text();
        }
        for (var program : List.of("shadow", "shadow_solid", "shadow_cutout")) {
            shadow = program(source, program, defines);
            if (shadow != null) {
                break;
            }
        }
        if (shadow != null) {
            // Iris's shadow programs for each kind of geometry, each falling back to the shadow program.
            for (var program : List.of("shadow_solid", "shadow_cutout", "shadow_water", "shadow_entities",
                    "shadow_block")) {
                var stage = program.equals(shadow.name()) ? shadow : program(source, program, defines);
                shadowPrograms.put(program, stage != null ? stage : shadow);
            }
        }
        for (var extra : EXTRA_PROGRAMS) {
            var stage = extra.equals("gbuffers_terrain") ? (terrain != null && terrain.name().equals(extra) ? terrain : null)
                : program(source, extra, defines);
            if (stage != null) {
                programs.put(extra, stage);
            }
        }
        for (var other : OTHER_WORLD_PROGRAMS) {
            if (find(source, other + ".fsh") != null) {
                unsupported.add(other);
            }
        }
    }

    /** Reads the pack's names for its options, in English and then the game's language over it. */
    private void readLang(Source source) throws IOException {
        String language = "en_us";
        try {
            language = Minecraft.getInstance().options.languageCode;
        } catch (RuntimeException | LinkageError ignored) {
            // Outside the game, as in tests: English only.
        }
        for (var code : language.equals("en_us") ? List.of("en_us") : List.of("en_us", language)) {
            // Packs name the file en_us.lang or en_US.lang, as the game's older language codes were written.
            String text = source.read("/lang/" + code + ".lang");
            int underscore = code.indexOf('_');
            if (text == null && underscore > 0) {
                text = source.read("/lang/" + code.substring(0, underscore + 1)
                    + code.substring(underscore + 1).toUpperCase(Locale.ROOT) + ".lang");
            }
            if (text == null) {
                continue;
            }
            // Lang files are UTF-8; the source reads bytes one to one.
            text = new String(text.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            for (String line : text.split("\\R")) {
                int equals = line.indexOf('=');
                if (equals > 0 && !line.startsWith("#")) {
                    lang.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
                }
            }
        }
    }

    /** Reads the image and raw files of every texture shaders.properties binds. */
    private void readTextures(Source source) throws IOException {
        var specs = new ArrayList<PackProperties.TextureSpec>();
        directives.stageTextures.values().forEach(map -> specs.addAll(map.values()));
        specs.addAll(directives.customTextures.values());
        if (directives.noise != null) {
            specs.add(directives.noise);
        }
        for (var spec : specs) {
            String path = spec.path();
            if (path.contains(":") || textureFiles.containsKey(path)) {
                continue;
            }
            String file = path.startsWith("/") ? path : "/" + path;
            String text = source.read(PackPreprocessor.normalize(file));
            if (text == null && !folder.isEmpty()) {
                text = source.read(PackPreprocessor.normalize("/" + folder + file));
            }
            if (text != null) {
                textureFiles.put(path, text.getBytes(StandardCharsets.ISO_8859_1));
                String meta = source.read(PackPreprocessor.normalize(file + ".mcmeta"));
                if (meta == null && !folder.isEmpty()) {
                    meta = source.read(PackPreprocessor.normalize("/" + folder + file + ".mcmeta"));
                }
                if (meta != null) {
                    textureFiles.put(path + ".mcmeta", meta.getBytes(StandardCharsets.ISO_8859_1));
                }
            }
        }
    }

    /** The path of a program file, in the dimension's folder first, or null. */
    private String find(Source source, String file) throws IOException {
        if (!folder.isEmpty() && source.read("/" + folder + "/" + file) != null) {
            return "/" + folder + "/" + file;
        }
        return source.read("/" + file) != null ? "/" + file : null;
    }

    private static final Pattern CLOUDS_OFF = Pattern.compile(
        "(?m)^\\s*clouds\\s*=\\s*off\\b");
    private static final Pattern MAIN_STARTS_WITH_DISCARD = Pattern.compile(
        "void\\s+main\\s*\\(\\s*(void)?\\s*\\)\\s*\\{\\s*discard\\s*;");

    /** Whether a preprocessed fragment program's main function discards before anything else. */
    static boolean alwaysDiscards(String fragment) {
        return fragment != null && MAIN_STARTS_WITH_DISCARD.matcher(fragment).find();
    }

    /** The first of these programs the pack has, as Iris falls back from one to the next. */
    private Stage first(Source source, Map<String, String> defines, String... programs) throws IOException {
        for (var program : programs) {
            var stage = program(source, program, defines);
            if (stage != null) {
                return stage;
            }
        }
        return null;
    }

    /** A pass's compute programs: {@code <pass>.csh}, then {@code <pass>_a.csh} to {@code <pass>_z.csh}. */
    private List<Compute> computes(Source source, String pass, Map<String, String> defines, int mask) throws IOException {
        var out = new ArrayList<Compute>();
        for (int suffix = -1; suffix < 26; suffix++) {
            if ((mask & (1 << (suffix + 1))) == 0) continue;
            String program = suffix < 0 ? pass : pass + "_" + (char) ('a' + suffix);
            String path = find(source, program + ".csh");
            if (path == null) {
                continue;
            }
            if (!directives.programEnabled(folder, program, macros)) {
                switchedOff.add(program);
                continue;
            }
            var processed = PackPreprocessor.process(source.read(path), path, source, defines);
            if (processed.error() != null) {
                disabled.add(program);
                continue;
            }
            missingIncludes.addAll(processed.missing());
            usesLightning |= mayUseLightning(processed.text());
            out.add(new Compute(program, processed.text(), processed.version()));
        }
        return out;
    }

    private Stage program(Source source, String program, Map<String, String> defines) throws IOException {
        String fragmentPath = find(source, program + ".fsh");
        if (fragmentPath == null) {
            return null;
        }
        if (!directives.programEnabled(folder, program, macros)) {
            switchedOff.add(program);
            return null;
        }
        String vertexPath = find(source, program + ".vsh");
        var fragment = PackPreprocessor.process(source.read(fragmentPath), fragmentPath, source, defines);
        if (fragment.error() != null) {
            disabled.add(program);
            return null;
        }
        missingIncludes.addAll(fragment.missing());
        int version = fragment.version();
        String vertexText = null;
        if (vertexPath != null) {
            var vertex = PackPreprocessor.process(source.read(vertexPath), vertexPath, source, defines);
            missingIncludes.addAll(vertex.missing());
            version = Math.max(version, vertex.version());
            if (vertex.error() != null) {
                disabled.add(program);
                return null;
            }
            vertexText = vertex.text();
        }
        String geometryPath = find(source, program + ".gsh");
        if (geometryPath != null && vertexText != null) {
            var geometry = PackPreprocessor.process(source.read(geometryPath), geometryPath, source, defines);
            if (geometry.error() != null) {
                disabled.add(program);
                return null;
            }
            missingIncludes.addAll(geometry.missing());
            version = Math.max(version, geometry.version());
            // Run as a geometry stage where the GPU has one; a pass-through program also folds into the vertex
            // program for GPUs without.
            String folded = foldGeometry(vertexText, geometry.text());
            if (folded == null) {
                geometryPrograms.add(program);
            }
            usesLightning |= mayUseLightning(geometry.text()) || mayUseLightning(vertexText) || mayUseLightning(fragment.text());
            return new Stage(program, vertexText, fragment.text(), version, geometry.text(), folded);
        }
        usesLightning |= mayUseLightning(vertexText) || mayUseLightning(fragment.text());
        return new Stage(program, vertexText, fragment.text(), version);
    }

    /** Programs whose geometry program does more than pass each vertex through: they need a geometry stage. */
    final List<String> geometryPrograms = new ArrayList<>();

    private static final Pattern GEOMETRY_IN = Pattern.compile(
        "(?m)^\\s*((?:flat|smooth|noperspective)\\s+)?in\\s+(\\w+)\\s+(\\w+)\\s*\\[\\s*\\d*\\s*\\]\\s*;");
    private static final Pattern GEOMETRY_OUT = Pattern.compile(
        "(?m)^\\s*((?:flat|smooth|noperspective)\\s+)?out\\s+(\\w+)\\s+(\\w+)\\s*;");
    private static final Pattern GEOMETRY_COPY = Pattern.compile("\\b(\\w+)\\s*=\\s*(\\w+)\\s*\\[\\s*\\w+\\s*\\]\\s*;");

    /**
     * Folds a geometry program that only passes each triangle's vertices on into the vertex program: every output
     * the geometry program copies from an input is written from the vertex program's matching output instead.
     * Outputs it computes from the whole triangle get a plain value (16 for a texture resolution, else 0). Returns
     * null for a geometry program that adds, drops or moves vertices.
     */
    static String foldGeometry(String vertex, String geometry) {
        var layout = Pattern.compile("layout\\s*\\(\\s*triangle_strip\\s*,\\s*max_vertices\\s*=\\s*(\\d+)\\s*\\)")
            .matcher(geometry);
        if (!layout.find() || Integer.parseInt(layout.group(1)) != 3
                || !Pattern.compile("layout\\s*\\(\\s*triangles\\s*\\)\\s*in").matcher(geometry).find()
                || Pattern.compile("\\b(in|out)\\s+\\w+\\s*\\{").matcher(geometry).find()
                || !Pattern.compile("gl_Position\\s*=\\s*gl_in\\s*\\[\\s*\\w+\\s*\\]\\s*\\.\\s*gl_Position\\s*;")
                    .matcher(geometry).find()
                || count(geometry, "EmitVertex") != 1) {
            return null;
        }
        var inputs = new HashSet<String>();
        var matcher = GEOMETRY_IN.matcher(geometry);
        while (matcher.find()) {
            inputs.add(matcher.group(3));
        }
        var copies = new HashMap<String, String>();
        matcher = GEOMETRY_COPY.matcher(geometry);
        while (matcher.find()) {
            if (inputs.contains(matcher.group(2))) {
                copies.put(matcher.group(1), matcher.group(2));
            }
        }
        var declarations = new StringBuilder();
        var assignments = new StringBuilder();
        matcher = GEOMETRY_OUT.matcher(geometry);
        while (matcher.find()) {
            String qualifier = matcher.group(1) == null ? "" : matcher.group(1);
            String type = matcher.group(2);
            String name = matcher.group(3);
            declarations.append(qualifier).append("out ").append(type).append(' ').append(name).append(";\n");
            String from = copies.get(name);
            String value = from != null ? from
                : name.toLowerCase(Locale.ROOT).contains("resolution") ? type + "(16)" : type + "(0)";
            assignments.append("    ").append(name).append(" = ").append(value).append(";\n");
        }
        var main = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(void)?\\s*\\)").matcher(vertex);
        if (!main.find()) {
            return null;
        }
        String renamed = vertex.substring(0, main.start()) + "void amethystVertexMain()" + vertex.substring(main.end());
        // Declarations go after the #version line and any extensions, ahead of the program's own code.
        int insert = 0;
        var head = Pattern.compile("(?m)^\\s*#\\s*(version|extension)\\b.*$").matcher(renamed);
        while (head.find()) {
            insert = head.end() + 1;
        }
        insert = Math.min(insert, renamed.length());
        return renamed.substring(0, insert) + declarations + renamed.substring(insert)
            + "\nvoid main() {\n    amethystVertexMain();\n" + assignments + "}\n";
    }

    private static int count(String text, String word) {
        var matcher = Pattern.compile("\\b" + word + "\\s*\\(").matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
