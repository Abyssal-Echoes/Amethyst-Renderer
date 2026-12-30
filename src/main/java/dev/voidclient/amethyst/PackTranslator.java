package dev.voidclient.amethyst;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites shader pack programs written for OpenGL, in the format Iris and OptiFine use, into the Vulkan GLSL
 * that the game compiles. Loose uniforms move into one uniform block, varyings get matching locations by name,
 * fragment outputs get the locations of their render targets, and the old built-in variables and functions are
 * replaced. Full-screen programs draw one triangle; terrain programs read the game's own terrain vertices. Has no
 * game state, so it can be tested on its own.
 */
final class PackTranslator {
    /**
     * Whether a pack's near water can stand among its distant water. Sildur's, MakeUp and MCVHSV2 finish the color of both in
     * the water programs themselves. Others finish near water in full-screen programs, which take it for something else
     * past the render distance: on Photon it became dark specks.
     */
    static boolean fadesWater(String near, String distant) {
        return near.contains("funReflections") && distant.contains("funReflections")
            || near.contains("water_shader(") && distant.contains("water_shader_dh(")
            || near.contains("TransformScreenToWorldPoint") && distant.contains("amethystDistance() * dhFarPlane");
    }

    private static final Pattern DISTANT_DEPTH_USE = Pattern.compile("(?<!sampler2D )\\bdhDepthTex[01]?\\b");

    /**
     * Whether a near water program takes a sea floor of distant terrain for the sky: it measures the water's depth with
     * depthtex1 and never looks at the depth of distant terrain. The water was then as opaque as over an abyss.
     */
    static boolean missesDistantFloor(String near) {
        return near.contains("depthtex1") && !DISTANT_DEPTH_USE.matcher(COMMENT.matcher(near).replaceAll(" ")).find();
    }

    private static final Pattern COLOR_INPUT = Pattern.compile("\\b(?:in|varying)\\s+(?:\\w+\\s+)*vec[34]\\s+(\\w+)");
    private static final Pattern COLOR_COPY = Pattern.compile("\\bvec3\\s+(\\w+)\\s*=\\s*(\\w+)\\.rgb\\s*;");

    /**
     * Whether a pack works out the color of near and of distant water with the same lines, starting from the vertex
     * color. Near water's is the biome's tint alone, while Distant Horizons multiplies the texture's gray into it:
     * Complementary, which raises the green to a minimum, made distant water darker and greener, with an edge along the
     * last chunks. Such packs get the tint alone. Others show the vertex color itself and need the gray in it.
     */
    static boolean sharesWaterTint(String near, String distant) {
        var copies = colorCopies(near);
        copies.retainAll(colorCopies(distant));
        return !copies.isEmpty();
    }

    private static Set<String> colorCopies(String source) {
        var inputs = new HashSet<String>();
        COLOR_INPUT.matcher(source).results().forEach(match -> inputs.add(match.group(1)));
        var copies = new HashSet<String>();
        COLOR_COPY.matcher(source).results().filter(match -> inputs.contains(match.group(2)))
            .forEach(match -> copies.add(match.group(1) + "=" + match.group(2)));
        return copies;
    }

    private static final Pattern DISCARD = Pattern.compile(
        "\\bdiscard\\s*;(\\s*return\\s*;)?");
    /** Every value the frame uniform block holds, in its std140 order. {@link PackUniforms} writes the same. */
    static final List<String[]> UNIFORMS = List.of(
        new String[] {"mat4", "gbufferModelView"}, new String[] {"mat4", "gbufferModelViewInverse"},
        new String[] {"mat4", "gbufferProjection"}, new String[] {"mat4", "gbufferProjectionInverse"},
        new String[] {"mat4", "gbufferPreviousModelView"}, new String[] {"mat4", "gbufferPreviousProjection"},
        new String[] {"mat4", "shadowModelView"}, new String[] {"mat4", "shadowModelViewInverse"},
        new String[] {"mat4", "shadowProjection"}, new String[] {"mat4", "shadowProjectionInverse"},
        new String[] {"mat4", "amethystLevelProjectionInverse"},
        new String[] {"mat4", "dhProjection"}, new String[] {"mat4", "dhProjectionInverse"},
        new String[] {"mat4", "dhPreviousProjection"},
        new String[] {"vec3", "cameraPosition"}, new String[] {"vec3", "previousCameraPosition"},
        new String[] {"vec3", "sunPosition"}, new String[] {"vec3", "moonPosition"},
        new String[] {"vec3", "shadowLightPosition"}, new String[] {"vec3", "upPosition"},
        new String[] {"vec3", "fogColor"}, new String[] {"vec3", "skyColor"},
        new String[] {"ivec2", "eyeBrightness"}, new String[] {"ivec2", "eyeBrightnessSmooth"},
        new String[] {"float", "viewWidth"}, new String[] {"float", "viewHeight"},
        new String[] {"float", "aspectRatio"}, new String[] {"float", "near"}, new String[] {"float", "far"},
        new String[] {"float", "frameTimeCounter"}, new String[] {"float", "frameTime"},
        new String[] {"float", "sunAngle"}, new String[] {"float", "shadowAngle"},
        new String[] {"float", "rainStrength"}, new String[] {"float", "wetness"},
        new String[] {"float", "eyeAltitude"}, new String[] {"float", "centerDepthSmooth"},
        new String[] {"float", "screenBrightness"}, new String[] {"float", "nightVision"},
        new String[] {"float", "blindness"}, new String[] {"float", "darknessFactor"},
        new String[] {"float", "fogStart"}, new String[] {"float", "fogEnd"}, new String[] {"float", "fogDensity"},
        new String[] {"int", "frameCounter"}, new String[] {"int", "worldTime"}, new String[] {"int", "worldDay"},
        new String[] {"int", "moonPhase"}, new String[] {"int", "isEyeInWater"}, new String[] {"int", "hideGUI"},
        new String[] {"int", "heldItemId"}, new String[] {"int", "heldBlockLightValue"},
        new String[] {"int", "heldItemId2"}, new String[] {"int", "heldBlockLightValue2"},
        new String[] {"float", "dhNearPlane"}, new String[] {"float", "dhFarPlane"},
        new String[] {"int", "dhRenderDistance"},
        // Iris's own uniforms, which packs read under IS_IRIS.
        new String[] {"vec3", "eyePosition"}, new String[] {"vec3", "relativeEyePosition"},
        new String[] {"ivec3", "cameraPositionInt"}, new String[] {"vec3", "cameraPositionFract"},
        new String[] {"ivec3", "previousCameraPositionInt"}, new String[] {"vec3", "previousCameraPositionFract"},
        new String[] {"vec4", "lightningBoltPosition"},
        new String[] {"float", "cloudHeight"}, new String[] {"int", "bedrockLevel"}, new String[] {"int", "heightLimit"},
        new String[] {"int", "logicalHeightLimit"}, new String[] {"float", "ambientLight"},
        new String[] {"bool", "isRightHanded"}, new String[] {"bool", "isSpectator"},
        new String[] {"float", "currentPlayerHealth"}, new String[] {"float", "maxPlayerHealth"},
        new String[] {"float", "currentPlayerHunger"}, new String[] {"float", "maxPlayerHunger"},
        new String[] {"float", "currentPlayerAir"}, new String[] {"float", "maxPlayerAir"},
        new String[] {"float", "thunderStrength"}, new String[] {"bool", "hasCeiling"},
        new String[] {"bool", "hasSkylight"},
        new String[] {"vec3", "endFlashPosition"}, new String[] {"float", "endFlashIntensity"},
        new String[] {"float", "previousEndFlashIntensity"}, new String[] {"int", "biome"},
        new String[] {"int", "biome_category"}, new String[] {"int", "biome_precipitation"},
        new String[] {"float", "temperature"}, new String[] {"float", "rainfall"});
    static final String BLOCK = "AmethystFrame";
    private static final Pattern RESERVED = Pattern.compile(
        "\\b(input|output|active|filter|common|partition|resource|sizeof|cast|namespace|using)\\b");
    /** Old names for the color buffers, as OptiFine defines them. */
    static final Map<String, String> ALIASES = Map.ofEntries(
        Map.entry("gcolor", "colortex0"), Map.entry("gdepth", "colortex1"), Map.entry("gnormal", "colortex2"),
        Map.entry("composite", "colortex3"), Map.entry("gaux1", "colortex4"), Map.entry("gaux2", "colortex5"),
        Map.entry("gaux3", "colortex6"), Map.entry("gaux4", "colortex7"), Map.entry("gdepthtex", "depthtex0"),
        Map.entry("watershadow", "shadowtex0"), Map.entry("shadow", "shadowtex0"),
        Map.entry("shadowcolor", "shadowcolor0"));
    static final int COLOR_BUFFERS = 16;
    /** A pack's own {@code #define NAME}, at the start of a line. */
    private static final Pattern REDEFINE = Pattern.compile("(?m)^([ \\t]*)#[ \\t]*define[ \\t]+(\\w+)\\b");

    /** The macros Iris defines for every program, with Amethyst's own. */
    static final Map<String, String> STANDARD_DEFINES = standardDefines();

    private static Map<String, String> standardDefines() {
        var map = new LinkedHashMap<String, String>();
        map.put("MC_VERSION", "260300");
        map.put("MC_GL_VERSION", "460");
        map.put("MC_GLSL_VERSION", "460");
        map.put("AMETHYST", "");
        // Amethyst follows Iris's behavior (render stages, sun position in the End, per-draw ids, Iris's uniforms),
        // so packs take the code they wrote and tested for Iris. IRIS_VERSION stays undefined: features that need a
        // given Iris release, such as compute programs and custom images, are not all there.
        map.put("IS_IRIS", "");
        // What Complementary asks for in place of Iris 1.11.3 or newer: at_midBlock leads to a block's exact center.
        map.put("EUPHORIA_PATCHES_AT_MIDBLOCK_FIX", "");
        map.put("MC_RENDER_QUALITY", "1.0");
        map.put("MC_SHADOW_QUALITY", "1.0");
        map.put("MC_HAND_DEPTH", "0.125");
        map.put("MC_TEXTURE_FORMAT_LAB_PBR", "");
        // Iris defines these whenever normal and specular maps may be bound; Amethyst binds flat ones.
        map.put("MC_NORMAL_MAP", "");
        map.put("MC_SPECULAR_MAP", "");
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            map.put("MC_OS_WINDOWS", "");
        }
        // Distant Horizons' material groups, which dh programs compare dhMaterialId with.
        map.put("DH_BLOCK_UNKNOWN", "0");
        map.put("DH_BLOCK_LEAVES", "1");
        map.put("DH_BLOCK_STONE", "2");
        map.put("DH_BLOCK_WOOD", "3");
        map.put("DH_BLOCK_METAL", "4");
        map.put("DH_BLOCK_DIRT", "5");
        map.put("DH_BLOCK_LAVA", "6");
        map.put("DH_BLOCK_DEEPSLATE", "7");
        map.put("DH_BLOCK_SNOW", "8");
        map.put("DH_BLOCK_SAND", "9");
        map.put("DH_BLOCK_TERRACOTTA", "10");
        map.put("DH_BLOCK_NETHER_STONE", "11");
        map.put("DH_BLOCK_WATER", "12");
        map.put("DH_BLOCK_GRASS", "13");
        map.put("DH_BLOCK_AIR", "14");
        map.put("DH_BLOCK_ILLUMINATED", "15");
        String[] stages = {"NONE", "SKY", "SUNSET", "CUSTOM_SKY", "SUN", "MOON", "STARS", "VOID", "TERRAIN_SOLID",
            "TERRAIN_CUTOUT_MIPPED", "TERRAIN_CUTOUT", "ENTITIES", "BLOCK_ENTITIES", "DESTROY", "OUTLINE", "DEBUG",
            "HAND_SOLID", "TERRAIN_TRANSLUCENT", "TRIPWIRE", "PARTICLES", "CLOUDS", "RAIN_SNOW", "WORLD_BORDER",
            "HAND_TRANSLUCENT"};
        for (int i = 0; i < stages.length; i++) {
            map.put("MC_RENDER_STAGE_" + stages[i], Integer.toString(i));
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * The macros that name the graphics card, as Iris sets them: packs switch on workarounds for a maker's drivers by
     * them, such as Complementary's for a crash on AMD. OpenGL calls AMD's cards ATI on Windows, so they get both names.
     */
    static Map<String, String> graphicsCard(String vendor, String name) {
        String maker = vendor == null ? "" : vendor.toUpperCase(Locale.ROOT);
        String card = name == null ? "" : name.toUpperCase(Locale.ROOT);
        var map = new LinkedHashMap<String, String>();
        if (maker.contains("NVIDIA")) {
            map.put("MC_GL_VENDOR_NVIDIA", "");
            map.put(card.contains("QUADRO") || card.contains("NVS") ? "MC_GL_RENDERER_QUADRO" : "MC_GL_RENDERER_GEFORCE", "");
        } else if (maker.contains("AMD")) {
            map.put("MC_GL_VENDOR_AMD", "");
            map.put("MC_GL_VENDOR_ATI", "");
            map.put("MC_GL_RENDERER_RADEON", "");
        } else if (maker.contains("INTEL")) {
            map.put("MC_GL_VENDOR_INTEL", "");
            map.put("MC_GL_RENDERER_INTEL", "");
        } else {
            map.put("MC_GL_VENDOR_OTHER", "");
            map.put("MC_GL_RENDERER_OTHER", "");
        }
        return map;
    }

    private static final Pattern OCCLUSION = Pattern.compile(
        "(?m)^\\s*const\\s+float\\s+ambientOcclusionLevel\\s*=\\s*(\\d*\\.?\\d+)");

    /** How much of the game's corner shading a program asks for, or {@code before} when it does not say. */
    static float occlusionLevel(String source, float before) {
        var match = source == null || ShaderPack.FAST_SOURCE && !source.contains("ambientOcclusionLevel") ? null : OCCLUSION.matcher(source);
        return match != null && match.find() ? Math.clamp(Float.parseFloat(match.group(1)), 0.0F, 1.0F) : before;
    }

    /** What terrain programs need to follow a pack's {@code separateAo} and occlusion level, or nothing. */
    static String occlusionDefines(boolean separate, float level) {
        return !separate && level == 1.0F ? "" : "#define AMETHYST_AO_LEVEL " + level + "\n"
            + (separate ? "#define AMETHYST_SEPARATE_AO\n" : "");
    }

    /** Macros as {@code #define} lines. */
    static String defineLines(Map<String, String> defines) {
        var out = new StringBuilder();
        defines.forEach((name, value) -> out.append("#define ").append(name).append(' ').append(value).append('\n'));
        return out.toString();
    }

    /** What a program draws. */
    enum Mode {
        /** One full-screen triangle into the color buffers. */
        FULLSCREEN,
        /** One full-screen triangle into the game's image. */
        FINAL,
        /** The world's solid and cut-out terrain, from the game's own terrain vertices. */
        TERRAIN,
        /** The same terrain seen from the sun or moon, into the shadow map. */
        SHADOW,
        /** The sky, as one full-screen triangle behind everything the game drew. */
        SKY,
        /** Water and other translucent terrain, blended over the opaque world. */
        WATER,
        /** Entities, block entities and dropped items, from the game's own entity vertices. */
        ENTITY,
        /** See-through entities, blended over the world. */
        ENTITY_TRANSLUCENT,
        /** Rain and snow, from the game's particle vertices, blended over the world. */
        WEATHER,
        /** Solid particles, from the game's particle vertices. */
        PARTICLES,
        /** See-through particles, blended over the world. */
        PARTICLES_TRANSLUCENT,
        /** The sun and moon, behind everything the game drew. */
        CELESTIAL,
        /** Beacon beams. */
        BEACON,
        /** The enchantment glint over items and armor. */
        GLINT,
        /** The same glint where the game draws it together with the item or armor, from entity vertices. */
        GLINT_SHARED,
        /** Glowing eyes over spiders, endermen and phantoms. */
        EYES,
        /** Block entities such as chests, signs and beds, from the game's entity vertices. */
        BLOCK,
        /** Amethyst's distant terrain, one packed face per instance. */
        LOD,
        /** Water, ice and glass in Amethyst's distant terrain, blended over what is behind them. */
        LOD_WATER,
        /** The pack's own distant terrain program, dh_terrain, as for Distant Horizons. */
        DH_TERRAIN,
        /** The pack's dh_water program for distant water, ice and glass. */
        DH_WATER,
        /** Entities and block entities seen from the sun or moon, into the shadow map. */
        SHADOW_ENTITY,
        /** The game's clouds, each face read from its cloud face buffer, blended over the world. */
        CLOUDS,
        /** Breaking cracks, multiplied over the blocks being broken. */
        DAMAGED,
        /** Block outlines and other lines, widened on screen as the game does. */
        LINE,
        /** A compute program, which reads like a full-screen program and writes only images and buffers. */
        COMPUTE;

        /** The vertex layouts of the game's draws Amethyst draws again. */
        enum Layout { ENTITY, PARTICLE, COLOR_UV_LIGHT, UV, CLOUD, LINE }

        /** The game's vertex layout a program of this mode reads, for modes that read game entity vertices. */
        Layout layout() {
            return switch (this) {
                case WEATHER, PARTICLES, PARTICLES_TRANSLUCENT -> Layout.PARTICLE;
                case BEACON, DAMAGED -> Layout.COLOR_UV_LIGHT;
                case LINE -> Layout.LINE;
                case CELESTIAL, GLINT -> Layout.UV;
                case CLOUDS -> Layout.CLOUD;
                default -> Layout.ENTITY;
            };
        }

        /** Whether the program draws the world and so sees the world's matrices. */
        boolean world() {
            return this != FULLSCREEN && this != FINAL && this != COMPUTE;
        }

        /** Whether the program reads the game's entity vertices. */
        boolean entityVertices() {
            return this == ENTITY || this == ENTITY_TRANSLUCENT || this == WEATHER || this == PARTICLES
                || this == PARTICLES_TRANSLUCENT || this == CELESTIAL || this == BEACON || glint() || this == EYES
                || this == BLOCK || this == SHADOW_ENTITY || this == CLOUDS || this == DAMAGED || this == LINE;
        }

        /** Whether the program draws the enchantment glint. */
        boolean glint() {
            return this == GLINT || this == GLINT_SHARED;
        }

        /** Whether the program draws into the shadow map. */
        boolean shadow() {
            return this == SHADOW || this == SHADOW_ENTITY;
        }

        /** Whether the program reads vertices the game built, terrain or entities. */
        boolean gameVertices() {
            return terrainVertices() || entityVertices() || distant();
        }

        /** Whether the program draws Amethyst's distant terrain. */
        boolean distant() {
            return this == LOD || this == LOD_WATER || dh();
        }

        /** Whether the program is one of the pack's Distant Horizons programs, which see dhProjection. */
        boolean dh() {
            return this == DH_TERRAIN || this == DH_WATER;
        }

        /** Whether the program reads the game's per-draw transform blocks, as entities and distant terrain do. */
        boolean drawTransforms() {
            return entityVertices() || distant();
        }

        /** Whether the program reads the game's terrain vertices. */
        boolean terrainVertices() {
            return this == TERRAIN || this == SHADOW || this == WATER;
        }
    }

    /** A value a pack computes from other uniforms in its {@code shaders.properties}. */
    record Custom(String type, String name, String expression) {}

    private static final Pattern UNIFORM = Pattern.compile("(?m)^[ \\t]*uniform\\s+(?:(?:lowp|mediump|highp)\\s+)?(\\w+)\\s+([^;{]+);");
    private static final Pattern VARYING = Pattern.compile(
        "(?m)^[ \\t]*(?:layout\\s*\\([^)]*\\)\\s*)?((?:(?:flat|smooth|noperspective|centroid)\\s+)*)(varying|in|out|attribute)\\s+(?:(?:lowp|mediump|highp)\\s+)?(\\w+)\\s+(\\w+)\\s*(\\[[^\\]]*\\])?\\s*;");
    private static final Pattern MULTI_VARYING = Pattern.compile(
        "(?m)^([ \\t]*(?:layout\\s*\\([^)]*\\)\\s*)?(?:(?:flat|smooth|noperspective|centroid)\\s+)*(?:varying|in|out|attribute)\\s+(?:(?:lowp|mediump|highp)\\s+)?\\w+)[ \\t]+([^;(){}=\\n/]+,[^;(){}=\\n/]+);");
    private static final Pattern FRAG_DATA = Pattern.compile("gl_FragData\\s*\\[\\s*(\\d+)\\s*\\]");
    private static final Pattern TEX_COORD = Pattern.compile("gl_TexCoord\\s*\\[\\s*(\\d)\\s*\\]");
    private static final Pattern TARGETS = Pattern.compile(
        "/\\*\\s*(DRAWBUFFERS|RENDERTARGETS)\\s*:\\s*([0-9a-fA-F, ]+)\\*/");
    private static final Pattern VERSION = Pattern.compile("(?m)^[ \\t]*#version[^\\n]*$");
    private static final Pattern EXTENSION = Pattern.compile("(?m)^[ \\t]*#extension[^\\n]*$");
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)");
    private static final Pattern TEXTURE_SAMPLER = Pattern.compile(
        "\\buniform\\s+(?:(?:lowp|mediump|highp)\\s+)?sampler2D\\s+(?:\\w+\\s*,\\s*)*texture\\s*[,;]");
    private static final Pattern NON_CONSTANT_CONST = Pattern.compile(
        "\\bconst\\s+((?:mat[234](?:x[234])?|[dbiu]?vec[234]|float|int)\\s+\\w+\\s*=[^;]*\\b(?:transpose|inverse|determinant|outerProduct)\\s*\\()");
    private static final Pattern VANILLA_INPUTS = Pattern.compile(
        "\\b(Position|Color|UV0|UV1|UV2|Normal|ChunkPosition|ChunkVisibility|BufferStartOffsets|TerrainVertexBuffer)\\b");
    /**
     * Full-screen programs draw a quad from 0 to 1, two triangles of six vertices, as in Iris: packs scale these
     * positions to draw a pass into part of a buffer, which an oversized single triangle would not cover.
     */
    static final int FULLSCREEN_VERTICES = 6;
    /** Iris's quad vertex for each of the six: its four corners are drawn with indices 0, 1, 2, 2, 3, 0. */
    private static final String FULLSCREEN_INDEX = "(int[6](0, 1, 2, 2, 3, 0)[gl_VertexIndex])";
    private static final String FULLSCREEN_UV = "vec4(float(" + FULLSCREEN_INDEX + " == 1 || " + FULLSCREEN_INDEX
        + " == 2), float(" + FULLSCREEN_INDEX + " >= 2), 0.0, 1.0)";
    private static final String LIGHTMAP_MATRIX = "mat4(0.00390625, 0.0, 0.0, 0.0, 0.0, 0.00390625, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.03125, 0.03125, 0.0, 1.0)";

    private static final Pattern COLOR_OUTPUT = Pattern.compile("layout\\s*\\(\\s*location\\s*=\\s*\\d+\\s*\\)\\s*out\\s+");

    /**
     * The same program drawing only its depth: it leaves out the same pixels, but its colors go nowhere, so the driver
     * drops all work on them. Drawn first, it keeps the full program from lighting faces that nearer ones hide. Null
     * for programs that also write images or buffers, which would do so twice.
     */
    static Program depthOnly(Program program, boolean distant) {
        if (program.geometry() != null || WaterBlendPipeline.usesStorage(program)
                || program.fragment().contains("gl_FragDepth")) return null;
        var fragment = COLOR_OUTPUT.matcher(program.fragment()).replaceAll("");
        int main = fragment.lastIndexOf("void main() {");
        if (distant) fragment = fragment.substring(0, main) + "#undef AMETHYST_ALPHA_FAILS\n"
            + fragment.substring(main).replaceAll("\\bamethystPackMain\\(\\);", "");
        fragment = define(fragment, "AMETHYST_DEPTH_ONLY");
        return new Program(define(invariant(program).vertex(), "AMETHYST_DEPTH_ONLY"), fragment,
            program.samplers(), program.targets(), program.samplerTypes(), program.storageProblem());
    }

    /** The program with positions that come out the same to the last bit in both of its versions. */
    static Program invariant(Program program) {
        // Before anything reads or writes the position, and after the extensions, which come before all code.
        var vertex = program.vertex();
        int at = vertex.indexOf('\n') + 1;
        for (var line = EXTENSION.matcher(vertex); line.find(); ) at = Math.max(at, Math.min(vertex.length(), line.end() + 1));
        return new Program(vertex.substring(0, at) + "invariant gl_Position;\n" + vertex.substring(at), program.fragment(),
            program.samplers(), program.targets(), program.samplerTypes(), program.storageProblem(), program.geometry());
    }

    private static final Pattern ASSIGNED = Pattern.compile(
        "(?s)([A-Za-z_]\\w*)\\s*(\\.\\s*\\w+)?\\s*([-+*/]?)=(?!=)\\s*(.*)");
    private static final Pattern NAME = Pattern.compile("(?<![\\w.])[A-Za-z_]\\w*");
    /** What may take part in placing a vertex that stays where the game has it. */
    private static final Set<String> PLACING = Set.of("vec3", "vec4", "mat3", "mat4", "amethystModel", "ftransform",
        "gbufferModelView", "gbufferModelViewInverse", "amethystF_gbufferModelView", "amethystF_gbufferModelViewInverse",
        "gbufferProjection", "amethystF_gbufferProjection", "dhProjection", "amethystF_dhProjection", "xyz");

    /**
     * Whether a vertex program certainly puts vertices where the game does, but for a jitter on screen. Then a program of
     * Amethyst's own, which does nothing else, gives the same depth. Anything it does not know counts as moving them, such
     * as a curved world, or positions rounded to whole blocks.
     */
    static boolean keepsPlaces(String vertex) {
        int start = vertex.indexOf("void amethystPackMain()");
        if (start < 0) return false;
        int at = vertex.indexOf('{', start), depth = 0, end = at;
        for (; end < vertex.length(); end++) {
            char c = vertex.charAt(end);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) break;
        }
        var parts = vertex.substring(at + 1, end).split("[;{}]");
        var followed = new HashSet<>(Set.of("gl_Position"));
        boolean placed = false;
        for (int before = 0; before != followed.size(); ) {
            before = followed.size();
            for (var part : parts) {
                var code = part.strip();
                if (code.startsWith("#")) return false;
                var match = ASSIGNED.matcher(code);
                if (!match.find() || !followed.contains(match.group(1))) continue;
                String members = match.group(2) == null ? "" : match.group(2).replaceAll("[\\s.]", ""), value = match.group(4);
                if (match.group(1).equals("gl_Position")) placed = true;
                if (members.equals("xy") && Pattern.compile("(?i)jitter|taa|offset").matcher(value).find()) continue;
                // Changing a position again is only known to be harmless for the jitter above.
                if (!match.group(3).isEmpty() || !members.isEmpty() || value.matches("(?s).*\\d\\.?\\d*\\s*[-+].*|.*[-+]\\s*\\d.*")) return false;
                for (var name = NAME.matcher(value); name.find(); ) if (!PLACING.contains(name.group())) followed.add(name.group());
            }
        }
        // Every name followed must have been given its value here, from places alone.
        for (var name : followed) {
            boolean given = false;
            for (var part : parts) {
                var match = ASSIGNED.matcher(part.strip());
                given |= match.find() && match.group(1).equals(name);
            }
            if (!given) return false;
        }
        return placed;
    }

    /** A translated program pair and what it needs. */
    record Program(String vertex, String fragment, List<String> samplers, int[] targets, Map<String, String> samplerTypes,
            String storageProblem, String geometry) {
        Program(String vertex, String fragment, List<String> samplers, int[] targets, Map<String, String> samplerTypes) {
            this(vertex, fragment, samplers, targets, samplerTypes, null, null);
        }

        Program(String vertex, String fragment, List<String> samplers, int[] targets, Map<String, String> samplerTypes,
                String storageProblem) {
            this(vertex, fragment, samplers, targets, samplerTypes, storageProblem, null);
        }

        /** A sampler of a kind Amethyst can not feed yet, such as a 3D or integer texture, or null. */
        String unsupportedSampler() {
            if (storageProblem != null) {
                return storageProblem;
            }
            for (var entry : samplerTypes.entrySet()) {
                if (!entry.getValue().equals("sampler2D") && !entry.getValue().equals("sampler2DShadow")
                        && !entry.getValue().equals("sampler3D")) {
                    return entry.getValue() + " " + entry.getKey();
                }
            }
            return null;
        }
    }

    private PackTranslator() {}

    /**
     * The same program for the land past the blocks, the height field of {@link FarWorld}; null for programs that
     * cannot draw it. Every distant program has both ways in it.
     */
    static Program far(Program program) {
        if (program.geometry() != null || !program.vertex().contains("AMETHYST_FAR")) return null;
        return new Program(define(program.vertex(), "AMETHYST_FAR"), define(program.fragment(), "AMETHYST_FAR"),
            program.samplers(), program.targets(), program.samplerTypes());
    }

    private static String define(String source, String name) {
        var version = VERSION.matcher(source);
        int at = version.find() ? version.end() : 0;
        return source.substring(0, at) + "\n#define " + name + "\n" + source.substring(at);
    }

    /**
     * The pack's custom images while its programs are translated: image names and sampler names, each by its slot
     * in {@link PackStorage}'s set 1.
     */
    record Storage(Map<String, Integer> images, Map<String, Integer> samplers) {
        static final Storage NONE = new Storage(Map.of(), Map.of());

        /** The slots of a pack's images, in the order shaders.properties declares them. */
        static Storage of(Collection<PackStorage.ImageSpec> images) {
            var names = new HashMap<String, Integer>();
            var samplers = new HashMap<String, Integer>();
            int slot = 0;
            for (var image : images) {
                if (slot >= PackStorage.MAX_CUSTOM) {
                    break;
                }
                names.put(image.name(), slot);
                if (!image.sampler().equalsIgnoreCase("none")) {
                    samplers.put(image.sampler(), slot);
                }
                slot++;
            }
            return new Storage(names, samplers);
        }
    }

    static final ThreadLocal<Storage> STORAGE = ThreadLocal.withInitial(() -> Storage.NONE);

    private static final Pattern IMAGE_DECLARATION = Pattern.compile("(?m)^[ \\t]*((?:(?:layout\\s*\\([^)]*\\)"
        + "|coherent|volatile|restrict|readonly|writeonly|uniform|highp|mediump|lowp)\\s*)+)\\b([iu]?image(?:1D|2D|3D"
        + "|1DArray|2DArray|Cube|CubeArray|2DRect|Buffer))\\s+(\\w+(?:\\s*,\\s*\\w+)*)\\s*;");
    // PackPreprocessor preserves active GLSL macros. A qualifier like SSBO_QUALIFIER can expand to readonly or
    // writeonly, or to nothing: keep its token for the GLSL compiler. Only a layout followed by the actual buffer
    // block keyword/name/open brace needs this remap. Consume comments first without rewriting their contents.
    private static final Pattern STORAGE_BUFFER = Pattern.compile(
        "//[^\\r\\n]*|/\\*[\\s\\S]*?\\*/|\\blayout\\s*\\(([^)]*)\\)\\s*((?:[A-Za-z_]\\w*\\s+)*)"
            + "\\bbuffer\\s+([A-Za-z_]\\w*)(?=\\s*\\{)");
    private static final Pattern LAYOUT = Pattern.compile("layout\\s*\\(([^)]*)\\)");

    /** The set 1 binding of an image a program declares, or -1 when Amethyst has no such image. */
    static int imageBinding(String name) {
        var colorImage = Pattern.compile("colorimg(\\d+)").matcher(name);
        if (colorImage.matches()) {
            int index = Integer.parseInt(colorImage.group(1));
            return index < 16 ? PackStorage.COLOR_IMAGES + index : -1;
        }
        var shadowImage = Pattern.compile("shadowcolorimg(\\d+)").matcher(name);
        if (shadowImage.matches()) {
            int index = Integer.parseInt(shadowImage.group(1));
            return index < 2 ? PackStorage.SHADOW_IMAGES + index : -1;
        }
        Integer slot = STORAGE.get().images().get(name);
        return slot == null ? -1 : PackStorage.CUSTOM_IMAGES + slot;
    }

    /**
     * Gives images and storage buffers their set 1 bindings, which Amethyst fills, and keeps their format and
     * memory qualifiers. Problems, such as an image the pack never declared in shaders.properties, go in {@code problems}.
     */
    static String storageDeclarations(String source, List<String> problems) {
        if (source.contains("image")) source = IMAGE_DECLARATION.matcher(source).replaceAll(match -> {
            String qualifiers = match.group(1);
            String type = match.group(2);
            if (!qualifiers.contains("uniform")) {
                return Matcher.quoteReplacement(match.group(0));
            }
            var layout = new StringBuilder();
            var layouts = LAYOUT.matcher(qualifiers);
            while (layouts.find()) {
                for (String argument : layouts.group(1).split(",")) {
                    String trimmed = argument.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("binding") && !trimmed.startsWith("set")) {
                        layout.append(", ").append(trimmed);
                    }
                }
            }
            String memory = LAYOUT.matcher(qualifiers).replaceAll("").replace("uniform", "").trim()
                .replaceAll("\\s+", " ");
            // Each image has its own slot even when GLSL declares multiple images together (Solas shadowcomp).
            var declarations = new StringJoiner("\n");
            for (String name : match.group(3).split("\\s*,\\s*")) {
                int binding = imageBinding(name);
                if (binding < 0) {
                    problems.add(type + " " + name);
                    declarations.add(qualifiers + type + " " + name + ";");
                } else {
                    declarations.add("layout(set = " + PackStorage.SET + ", binding = " + binding + layout + ") "
                        + (memory.isEmpty() ? "" : memory + " ") + "uniform " + type + " " + name + ";");
                }
            }
            return Matcher.quoteReplacement(declarations.toString());
        });
        if (source.contains("buffer") && source.contains("layout")) source = STORAGE_BUFFER.matcher(source).replaceAll(match -> {
            if (match.group(1) == null) return Matcher.quoteReplacement(match.group(0)); // comment
            int binding = 0;
            var layout = new StringBuilder();
            for (String argument : match.group(1).split(",")) {
                String trimmed = argument.trim();
                if (trimmed.startsWith("binding")) {
                    try {
                        binding = Integer.parseInt(trimmed.substring(trimmed.indexOf('=') + 1).trim());
                    } catch (NumberFormatException exception) {
                        binding = -1;
                    }
                } else if (!trimmed.isEmpty() && !trimmed.startsWith("set")) {
                    layout.append(", ").append(trimmed);
                }
            }
            if (binding < 0 || binding >= PackStorage.MAX_BUFFERS) {
                problems.add("buffer " + match.group(3));
                return Matcher.quoteReplacement(match.group(0));
            }
            return Matcher.quoteReplacement("layout(set = " + PackStorage.SET + ", binding = "
                + (PackStorage.BUFFERS + binding) + layout + ") " + match.group(2) + "buffer " + match.group(3));
        });
        return source;
    }

    private static final Pattern IO_BLOCK = Pattern.compile(
        "(?m)^[ \\t]*(in|out)[ \\t]+(\\w+)[ \\t]*\\{([^}]*)\\}[ \\t]*(\\w*)[ \\t]*(\\[[ \\t]*\\d*[ \\t]*\\])?[ \\t]*;");
    private static final Pattern BLOCK_MEMBER = Pattern.compile(
        "^((?:(?:flat|smooth|noperspective|centroid|highp|mediump|lowp)\\s+)*)(\\w+)\\s+(\\w+)\\s*(\\[\\s*\\d+\\s*\\])?$");
    /** Any comment but the marks of this class, which start with two at signs. */
    private static final Pattern COMMENT = Pattern.compile("//(?!@@)[^\n]*|/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern LINKED_VARYING = Pattern.compile(
        "(?m)^layout\\(location = (\\d+)\\) ((?:flat |noperspective |smooth |centroid )*)(in|out) (\\w+) (\\w+)(\\[\\d*\\])?;");

    /**
     * Makes the two stages agree as Vulkan needs, where OpenGL drivers are lenient. Interface blocks, which the
     * game's shader loader cannot take, become one varying per member at the same location in both stages, after
     * the stages' other varyings; and an input the fragment program reads but the vertex program never writes gets
     * an output that stays unset.
     */
    static String[] link(String... source) {
        // A varying in a comment is none: Sildur's comments one out for the Nether and the End.
        String[] stages = Arrays.stream(source).map(stage -> stage == null ? null
            : COMMENT.matcher(stage).replaceAll(" ")).toArray(String[]::new);
        String vertex = stages[0];
        int next = 0;
        for (String each : stages) {
            var used = LINKED_VARYING.matcher(each);
            while (used.find()) {
                if (!used.group(3).equals("in") || each != vertex) {
                    next = Math.max(next, Integer.parseInt(used.group(1)) + 1);
                }
            }
        }
        // Each block member's location, by block and member name, so the stages agree.
        var locations = new LinkedHashMap<String, Integer>();
        String[] out = stages.clone();
        for (int stage = 0; stage < out.length; stage++) {
            var match = IO_BLOCK.matcher(out[stage]);
            var result = new StringBuilder();
            while (match.find()) {
                String direction = match.group(1);
                String block = match.group(2);
                String instance = match.group(4);
                // A geometry program's input block is an array, one element per vertex.
                String perVertex = match.group(5) == null ? "" : "[]";
                var declarations = new StringBuilder();
                var members = new ArrayList<String>();
                for (String member : match.group(3).split(";")) {
                    String trimmed = member.trim().replaceAll("\\s+", " ");
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    var parts = BLOCK_MEMBER.matcher(trimmed);
                    if (!parts.matches()) {
                        // Leave a block that is not plain members to the compiler's own error.
                        declarations = null;
                        break;
                    }
                    String type = parts.group(2);
                    String name = parts.group(3);
                    String array = parts.group(4) == null ? "" : parts.group(4).replaceAll("\\s", "");
                    String key = block + "." + name;
                    if (!locations.containsKey(key)) {
                        locations.put(key, next);
                        int rows = type.matches("d?mat4.*") ? 4 : type.matches("d?mat3.*") ? 3
                            : type.matches("d?mat2.*") ? 2 : 1;
                        next += rows * (array.isEmpty() ? 1 : Integer.parseInt(array.substring(1, array.length() - 1)));
                    }
                    String qualifiers = parts.group(1).replaceAll("\\b(highp|mediump|lowp)\\s+", "");
                    boolean integer = type.startsWith("i") || type.startsWith("u") || type.startsWith("bool");
                    if (integer && !qualifiers.contains("flat")) {
                        qualifiers = "flat " + qualifiers;
                    }
                    // A geometry program's input and output blocks may share a name, so inputs get their own.
                    String prefix = perVertex.isEmpty() ? "amethystIo_" : "amethystIn_";
                    String flat = instance.isEmpty() ? name : prefix + block + "_" + name;
                    declarations.append("layout(location = ").append(locations.get(key)).append(") ")
                        .append(qualifiers).append(direction).append(' ').append(type).append(' ').append(flat)
                        .append(perVertex).append(array).append(";\n");
                    members.add(name);
                }
                if (declarations == null) {
                    match.appendReplacement(result, Matcher.quoteReplacement(match.group()));
                    continue;
                }
                match.appendReplacement(result, Matcher.quoteReplacement(declarations.toString()));
                if (!instance.isEmpty()) {
                    // Rewritten after the loop: instance.member becomes the flat name.
                    result.append("@@AMETHYST_INSTANCE ").append(perVertex.isEmpty() ? "amethystIo_" : "amethystIn_")
                        .append(block).append(' ').append(instance).append("@@\n");
                }
            }
            match.appendTail(result);
            String text = result.toString();
            var marker = Pattern.compile("@@AMETHYST_INSTANCE (\\w+?_\\w+) (\\w+)@@\\n").matcher(text);
            var instances = new ArrayList<String[]>();
            while (marker.find()) {
                instances.add(new String[] {marker.group(1), marker.group(2)});
            }
            text = marker.replaceAll("");
            for (var pair : instances) {
                text = Pattern.compile("\\b" + pair[1] + "\\s*\\[([^\\]\\[]*)\\]\\s*\\.\\s*(\\w+)").matcher(text)
                    .replaceAll(pair[0] + "_$2[$1]");
                text = Pattern.compile("\\b" + pair[1] + "\\s*\\.\\s*(\\w+)").matcher(text)
                    .replaceAll(pair[0] + "_$1");
            }
            out[stage] = text;
        }
        vertex = out[0];
        // The vertex program writes every location the next stage reads, as the game's pipeline checks.
        String fragment = out[out.length - 1];
        var readers = new ArrayList<String>();
        for (int stage = 1; stage < out.length; stage++) {
            readers.add(out[stage]);
        }
        var written = new HashSet<String>();
        var outputs = LINKED_VARYING.matcher(vertex);
        while (outputs.find()) {
            if (outputs.group(3).equals("out")) {
                written.add(outputs.group(1));
            }
        }
        var missing = new StringBuilder();
        for (String reader : readers) {
            var inputs = LINKED_VARYING.matcher(reader);
            while (inputs.find()) {
                if (inputs.group(3).equals("in") && !written.contains(inputs.group(1))) {
                    written.add(inputs.group(1));
                    String type = inputs.group(4);
                    boolean integer = type.startsWith("i") || type.startsWith("u") || type.equals("bool");
                    String qualifiers = inputs.group(2).isEmpty() && integer ? "flat " : inputs.group(2);
                    String array = inputs.group(6) == null || inputs.group(6).equals("[]") || reader != fragment
                        ? "" : inputs.group(6);
                    missing.append("layout(location = ").append(inputs.group(1)).append(") ").append(qualifiers)
                        .append("out ").append(type).append(" amethystUnwritten").append(inputs.group(1))
                        .append(array).append(";\n");
                }
            }
        }
        if (!missing.isEmpty()) {
            int main = vertex.lastIndexOf("\nvoid main()");
            vertex = main < 0 ? vertex : vertex.substring(0, main + 1) + missing + vertex.substring(main + 1);
        }
        out[0] = vertex;
        return out;
    }

    private static final Pattern VARYING_DECLARATION = Pattern.compile(
        "layout\\(location = (\\d+)\\)\\s*((?:(?:flat|noperspective|smooth|centroid)\\s+)*)(in|out)\\s+(\\w+)\\s+(\\w+)"
        + "\\s*(\\[\\s*\\d*\\s*\\])?\\s*;");

    /**
     * Vulkan holds 128 components of varyings, built-ins included, where OpenGL drivers pack them tighter or allow
     * more. Vertex outputs the fragment program never reads become plain variables, and the rest are numbered from
     * 0 without gaps, the same in both stages.
     */
    static String[] compactLocations(String[] stages) {
        for (String stage : stages) {
            if (stage == null) {
                return stages;
            }
        }
        boolean geometry = stages.length == 3;
        String vertex = stages[0];
        String fragment = stages[stages.length - 1];
        // Locations the fragment program reads, and with a geometry program, the ones it reads too; each with its
        // size in locations from any stage's declaration.
        var fragmentRead = new HashSet<Integer>();
        var read = new HashSet<Integer>();
        var sizes = new TreeMap<Integer, Integer>();
        var inputs = VARYING_DECLARATION.matcher(fragment);
        while (inputs.find()) {
            if (inputs.group(3).equals("in")) {
                int location = Integer.parseInt(inputs.group(1));
                fragmentRead.add(location);
                sizes.merge(location, locationSize(inputs.group(4), inputs.group(6)), Math::max);
            }
        }
        read.addAll(fragmentRead);
        if (geometry) {
            var geometryIn = VARYING_DECLARATION.matcher(stages[1]);
            while (geometryIn.find()) {
                if (geometryIn.group(3).equals("in")) {
                    int location = Integer.parseInt(geometryIn.group(1));
                    read.add(location);
                    sizes.merge(location, locationSize(geometryIn.group(4), null), Math::max);
                }
            }
        }
        var outputs = VARYING_DECLARATION.matcher(vertex);
        while (outputs.find()) {
            int location = Integer.parseInt(outputs.group(1));
            if (outputs.group(3).equals("out") && read.contains(location)) {
                sizes.merge(location, locationSize(outputs.group(4), outputs.group(6)), Math::max);
            }
        }
        var renumbered = new HashMap<Integer, Integer>();
        int next = 0;
        for (var entry : sizes.entrySet()) {
            renumbered.put(entry.getKey(), next);
            next += entry.getValue();
        }
        if (next > PackStorage.maxVaryings() && !geometry) {
            String[] shared = shareVaryings(vertex, fragment);
            if (shared != null) return compactLocations(shared);
        }
        var out = stages.clone();
        for (int index = 0; index < out.length; index++) {
            int stage = index;
            // Outputs nothing reads become plain variables; inputs keep their place, renumbered.
            boolean last = stage == out.length - 1;
            var keptOutputs = stage == 0 ? read : fragmentRead;
            out[stage] = VARYING_DECLARATION.matcher(out[stage]).replaceAll(match -> {
                boolean input = match.group(3).equals("in");
                if (stage == 0 && input || last && !input) {
                    // Vertex attributes and render targets.
                    return Matcher.quoteReplacement(match.group());
                }
                int old = Integer.parseInt(match.group(1));
                String array = match.group(6) == null ? "" : match.group(6);
                if (!input && !keptOutputs.contains(old)) {
                    return Matcher.quoteReplacement(match.group(4) + " " + match.group(5) + array + ";");
                }
                Integer location = renumbered.get(old);
                if (location == null) {
                    // An input nothing writes: it keeps a place past the others.
                    location = 64 + old;
                }
                return Matcher.quoteReplacement("layout(location = " + location + ") " + match.group(2)
                    + (input ? "in " : "out ") + match.group(4) + " " + match.group(5) + array + ";");
            });
        }
        return out;
    }

    private static final Pattern MAIN_HEAD = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)(?=\\s*\\{)");

    /**
     * Carries small varyings of the same kind together in vectors, for programs with more varyings than the GPU takes
     * (Photon's deferred on Intel). They become plain variables that main copies. Null if there is nothing to share.
     */
    private static String[] shareVaryings(String vertex, String fragment) {
        // By location: the interpolation, basic type, width and name in the vertex and in the fragment program.
        var written = smallVaryings(vertex, "out");
        var read = smallVaryings(fragment, "in");
        var groups = new TreeMap<String, List<Integer>>();
        for (var entry : read.entrySet()) {
            String[] from = written.get(entry.getKey()), to = entry.getValue();
            if (from == null || !from[1].equals(to[1]) || !from[2].equals(to[2])) continue;
            groups.computeIfAbsent(from[0] + '|' + to[0] + '|' + to[1], key -> new ArrayList<>()).add(entry.getKey());
        }
        int location = 1000;
        var out = new StringBuilder();
        var in = new StringBuilder();
        var store = new StringBuilder();
        var load = new StringBuilder();
        var moved = new HashSet<Integer>();
        for (var group : groups.entrySet()) {
            String[] kind = group.getKey().split("\\|", -1);
            var left = group.getValue();
            left.sort(Comparator.comparingInt(l -> -Integer.parseInt(read.get(l)[2])));
            while (left.size() > 1) {
                var together = new ArrayList<Integer>();
                int width = 0;
                for (int each : left) {
                    int wide = Integer.parseInt(read.get(each)[2]);
                    if (width + wide <= 4) {
                        together.add(each);
                        width += wide;
                    }
                }
                left.removeAll(together);
                if (together.size() < 2) continue;
                String name = "amethystShared" + location;
                String type = kind[2] + "vec4 " + name + ";\n";
                out.append("layout(location = ").append(location).append(") ").append(kind[0]).append(" out ").append(type);
                in.append("layout(location = ").append(location).append(") ").append(kind[1]).append(" in ").append(type);
                store.append("    ").append(name).append(" = ").append(kind[2]).append("vec4(0);\n");
                int first = 0;
                for (int each : together) {
                    int wide = Integer.parseInt(read.get(each)[2]);
                    String part = name + '.' + "xyzw".substring(first, first + wide);
                    store.append("    ").append(part).append(" = ").append(written.get(each)[3]).append(";\n");
                    load.append("    ").append(read.get(each)[3]).append(" = ").append(part).append(";\n");
                    first += wide;
                }
                moved.addAll(together);
                location++;
            }
        }
        if (moved.isEmpty() || !MAIN_HEAD.matcher(vertex).find() || !MAIN_HEAD.matcher(fragment).find()) return null;
        return new String[] {
            MAIN_HEAD.matcher(plain(vertex, "out", moved)).replaceFirst("void amethystOwnMain()") + '\n' + out
                + "void main() {\n    amethystOwnMain();\n" + store + "}\n",
            MAIN_HEAD.matcher(plain(fragment, "in", moved)).replaceFirst("void amethystOwnMain()") + '\n' + in
                + "void main() {\n" + load + "    amethystOwnMain();\n}\n"};
    }

    private static Map<Integer, String[]> smallVaryings(String source, String direction) {
        var found = new TreeMap<Integer, String[]>();
        var match = VARYING_DECLARATION.matcher(source);
        while (match.find()) {
            String type = match.group(4);
            if (!match.group(3).equals(direction) || match.group(6) != null
                    || !type.matches("[iu]?vec[23]|float|u?int")) continue;
            String basic = type.startsWith("i") ? "i" : type.startsWith("u") ? "u" : "";
            String width = type.contains("vec") ? type.substring(type.length() - 1) : "1";
            found.put(Integer.parseInt(match.group(1)),
                new String[] {match.group(2).trim(), basic, width, match.group(5)});
        }
        return found;
    }

    /** The source with the varyings at these locations made plain variables. */
    private static String plain(String source, String direction, Set<Integer> locations) {
        return VARYING_DECLARATION.matcher(source).replaceAll(match -> Matcher.quoteReplacement(
            match.group(3).equals(direction) && locations.contains(Integer.parseInt(match.group(1)))
                ? match.group(4) + " " + match.group(5) + ";" : match.group()));
    }

    /**
     * Gives a geometry program the varyings the fragment program reads that it does not write itself, such as
     * Amethyst's own: each emitted vertex takes them from the input vertex it was placed from.
     */
    static String[] forwardThroughGeometry(String[] stages) {
        String vertex = stages[0];
        String geometry = stages[1];
        String fragment = stages[2];
        var geometryOut = new HashSet<Integer>();
        var geometryIn = new HashMap<Integer, String>();
        var matcher = VARYING_DECLARATION.matcher(geometry);
        while (matcher.find()) {
            int location = Integer.parseInt(matcher.group(1));
            if (matcher.group(3).equals("out")) {
                geometryOut.add(location);
            } else {
                geometryIn.put(location, matcher.group(5));
            }
        }
        var vertexOut = new HashSet<Integer>();
        matcher = VARYING_DECLARATION.matcher(vertex);
        while (matcher.find()) {
            if (matcher.group(3).equals("out")) {
                vertexOut.add(Integer.parseInt(matcher.group(1)));
            }
        }
        var declarations = new StringBuilder();
        var copies = new StringBuilder();
        matcher = VARYING_DECLARATION.matcher(fragment);
        while (matcher.find()) {
            int location = Integer.parseInt(matcher.group(1));
            if (!matcher.group(3).equals("in") || geometryOut.contains(location) || !vertexOut.contains(location)) {
                continue;
            }
            geometryOut.add(location);
            String qualifiers = matcher.group(2);
            String type = matcher.group(4);
            String array = matcher.group(6) == null ? "" : matcher.group(6);
            String input = geometryIn.get(location);
            if (input == null) {
                input = "amethystForwardIn" + location;
                declarations.append("layout(location = ").append(location).append(") ").append(qualifiers).append("in ")
                    .append(type).append(' ').append(input).append("[]").append(array).append(";\n");
            }
            declarations.append("layout(location = ").append(location).append(") ").append(qualifiers).append("out ")
                .append(type).append(" amethystForwardOut").append(location).append(array).append(";\n");
            copies.append("    amethystForwardOut").append(location).append(" = ").append(input)
                .append("[amethystEmitIndex];\n");
        }
        geometry = geometry.replace("//@@AMETHYST_FORWARD_DECLARATIONS@@\n", declarations.toString())
            .replace("//@@AMETHYST_FORWARD@@\n", copies.toString());
        return new String[] {vertex, geometry, fragment};
    }

    private static int locationSize(String type, String array) {
        int rows = type.matches("d?mat4.*") ? 4 : type.matches("d?mat3.*") ? 3 : type.matches("d?mat2.*") ? 2 : 1;
        if (type.startsWith("d") && (type.endsWith("3") || type.endsWith("4"))) {
            rows *= 2;
        }
        String count = array == null ? "" : array.replaceAll("[\\[\\]\\s]", "");
        return rows * (count.isEmpty() ? 1 : Integer.parseInt(count));
    }

    /** The render targets a fragment program writes, from its DRAWBUFFERS or RENDERTARGETS comment. */
    static int[] targets(String fragment) {
        int[] found = declaredTargets(fragment);
        return found == null ? new int[] {0} : found;
    }

    private static int[] declaredTargets(String fragment) {
        Matcher match = TARGETS.matcher(fragment);
        int[] result = null;
        while (match.find()) {
            String text = match.group(2).trim();
            // RENDERTARGETS lists decimal numbers, so "13" is colortex13; DRAWBUFFERS has one digit per buffer.
            if (text.contains(",") || match.group(1).equals("RENDERTARGETS")) {
                result = Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                    .mapToInt(Integer::parseInt).toArray();
            } else {
                result = text.chars().map(c -> Character.digit(c, 16)).toArray();
            }
        }
        return result;
    }

    /** Translates a full-screen program, as earlier versions did. */
    static Program translate(String vertex, String fragment, String defines, boolean finalPass) {
        return translate(vertex, fragment, defines, finalPass ? Mode.FINAL : Mode.FULLSCREEN, List.of(), 330);
    }

    /**
     * Translates one program.
     *
     * @param vertex the vertex source with includes resolved, or null to use a plain full-screen vertex shader
     * @param defines extra lines placed after the header, such as {@code #define MC_VERSION 260300}
     * @param customs the pack's custom uniforms, from {@link #customUniforms}
     * @param version the highest GLSL version the pack's sources asked for
     */
    static Program translate(String vertex, String fragment, String defines, Mode mode, List<Custom> customs,
            int version) {
        return translate(vertex, null, fragment, defines, mode, customs, version);
    }

    /** Iris's core-profile names, which it lets compatibility programs use without declaring them. */
    private static final String[][] CORE_NAMES = {
        {"in", "vec3", "vaPosition"}, {"in", "vec4", "vaColor"}, {"in", "vec2", "vaUV0"}, {"in", "ivec2", "vaUV1"},
        {"in", "ivec2", "vaUV2"}, {"in", "vec3", "vaNormal"}, {"uniform", "mat4", "modelViewMatrix"},
        {"uniform", "mat4", "modelViewMatrixInverse"}, {"uniform", "mat4", "projectionMatrix"},
        {"uniform", "mat4", "projectionMatrixInverse"}, {"uniform", "mat3", "normalMatrix"},
        {"uniform", "mat4", "textureMatrix"}, {"uniform", "vec3", "chunkOffset"},
    };

    /** Declares the core-profile names a world vertex program uses without declaring, after its directives. */
    static String declareCoreNames(String source) {
        var missing = new StringBuilder();
        for (var name : CORE_NAMES) {
            if (source.contains(name[2]) && Pattern.compile("\\b" + name[2] + "\\b").matcher(source).find()
                    && !Pattern.compile("\\b(in|attribute|uniform)\\s+(highp\\s+|mediump\\s+|lowp\\s+)?\\w+\\s+"
                        + name[2] + "\\b").matcher(source).find()) {
                missing.append(name[0]).append(' ').append(name[1]).append(' ').append(name[2]).append(";\n");
            }
        }
        if (missing.isEmpty()) {
            return source;
        }
        var directives = Pattern.compile("(?m)^[ \\t]*#[ \\t]*(version|extension)\\b.*$").matcher(source);
        int at = 0;
        while (directives.find()) {
            at = directives.end();
        }
        return source.substring(0, at) + (at > 0 ? "\n" : "") + missing + source.substring(at);
    }

    private static final Pattern REPROJECTION = Pattern.compile(
        "(?m)^[ \\t]*vec2[ \\t]+Reprojection[ \\t]*\\([ \\t]*(vec3|vec4)[ \\t]+(\\w+)[ \\t]*\\)[ \\s]*\\{");

    /**
     * Packs that predate distant terrain reproject it in their anti-aliasing as if it were at the far plane of the
     * near world (depth 1, where it leaves depthtex), so it smears sideways whenever the camera moves. In a
     * Reprojection(vec3 screenPosition) or Reprojection(vec4 viewPosition) function, the Chocapic13 form many packs
     * share, such a point is moved out to the distant terrain's real distance first, from dhDepthTex1. Packs that
     * reproject distant terrain themselves (they read dhPreviousProjection) are left alone, and nothing changes
     * without distant terrain.
     */
    static String distantReprojection(String source) {
        if (source.contains("dhPreviousProjection")) {
            return source;
        }
        var matcher = REPROJECTION.matcher(source);
        if (!matcher.find()) {
            return source;
        }
        int end = source.indexOf("\n}", matcher.end());
        if (end < 0 || !source.substring(matcher.end(), end).contains("gbufferPreviousProjection")) {
            return source;
        }
        var helpers = new StringBuilder("#ifdef DISTANT_HORIZONS\n");
        for (String[] uniform : new String[][] {{"sampler2D", "dhDepthTex1"}, {"mat4", "dhProjectionInverse"},
                {"mat4", "gbufferProjection"}}) {
            if (!Pattern.compile("\\buniform\\s+[^;]*\\b" + uniform[1] + "\\b").matcher(source).find()) {
                helpers.append("uniform ").append(uniform[0]).append(' ').append(uniform[1]).append(";\n");
            }
        }
        helpers.append("""
            float amethystDistantDepth(vec2 screen) {
                return textureLod(dhDepthTex1, screen, 0.0).r;
            }
            vec4 amethystDistantView(vec2 screen, float depth) {
                vec4 view = dhProjectionInverse * vec4(screen * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
                return view / view.w;
            }
            // A screen position (0 to 1, depth last) on the far plane: the distant terrain's, in the near projection.
            vec3 amethystDistantPosition(vec3 position) {
                if (position.z < 1.0) return position;
                float depth = amethystDistantDepth(position.xy);
                if (depth >= 1.0) return position;
                vec4 clip = gbufferProjection * amethystDistantView(position.xy, depth);
                return vec3(position.xy, clip.z / clip.w * 0.5 + 0.5);
            }
            // A view position on the far plane: the distant terrain's.
            vec4 amethystDistantPosition(vec4 view) {
                vec4 clip = gbufferProjection * vec4(view.xyz / view.w, 1.0);
                if (clip.w <= 0.0 || clip.z / clip.w < 0.9999) return view;
                vec2 screen = clip.xy / clip.w * 0.5 + 0.5;
                float depth = amethystDistantDepth(screen);
                if (depth >= 1.0) return view;
                return amethystDistantView(screen, depth);
            }
            #endif
            """);
        String name = matcher.group(2);
        return source.substring(0, matcher.start()) + helpers + source.substring(matcher.start(), matcher.end())
            + "\n#ifdef DISTANT_HORIZONS\n    " + name + " = amethystDistantPosition(" + name + ");\n#endif\n"
            + source.substring(matcher.end());
    }

    /** Translates a program with a geometry program between its vertex and fragment programs, or without (null). */
    static Program translate(String vertex, String geometry, String fragment, String defines, Mode mode,
            List<Custom> customs, int version) {
        return PackTranslationCache.translate(vertex, geometry, fragment, defines, mode, customs, version);
    }

    static Program translateUncached(String vertex, String geometry, String fragment, String defines, Mode mode,
            List<Custom> customs, int version) {
        if (vertex == null) {
            vertex = mode == Mode.TERRAIN || mode.entityVertices()
                ? "varying vec2 texcoord;\nvarying vec4 color;\nvarying vec2 lmcoord;\nvoid main() { gl_Position = ftransform();"
                    + " texcoord = gl_MultiTexCoord0.xy; lmcoord = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;"
                    + " color = gl_Color; }\n"
                : "varying vec2 texcoord;\nvoid main() { gl_Position = ftransform(); texcoord = gl_MultiTexCoord0.xy; }\n";
        }
        if (mode.world()) {
            vertex = declareCoreNames(vertex);
        }
        if (fragment != null && (mode == Mode.FULLSCREEN || mode == Mode.FINAL)) {
            fragment = distantReprojection(fragment);
        }
        var customNames = new HashSet<String>();
        for (var custom : customs) {
            customNames.add(custom.name());
        }
        var samplers = new LinkedHashMap<String, String>();
        var aliases = new TreeSet<String>();
        if (mode.terrainVertices()) {
            samplers.put("amethystBlockIds", "sampler2D");
        }
        if (mode.dh()) {
            samplers.put("amethystDistantAtlas", "sampler2D");
        }
        var vertexStage = new Stage(vertex, false, mode, customNames);
        var fragmentStage = new Stage(fragment, true, mode, customNames);
        Stage geometryStage = null;
        if (geometry != null) {
            geometryStage = new Stage(geometry, false, mode, customNames);
            geometryStage.geometry = true;
            vertexStage.geometryFollows = fragmentStage.geometryFollows = true;
        }
        vertexStage.scan(samplers, aliases);
        fragmentStage.scan(samplers, aliases);
        vertexStage.overlay |= fragmentStage.overlay;
        vertexStage.handsOver = fragmentStage.handsOver = geometryStage == null && mode.distant();
        if (geometryStage == null && (mode == Mode.DH_TERRAIN || mode == Mode.LOD)) {
            samplers.put("amethystDistantAtlas", "sampler2D");
            vertexStage.cutout = fragmentStage.cutout = true;
            if (mode == Mode.DH_TERRAIN) {
                fragmentStage.lodColor = LodTexture.colorInput(vertexStage.source, vertexStage.outputs, fragmentStage.inputs);
            } else if (LodTexture.ALBEDO.matcher(fragmentStage.source).find()
                    && ("sampler2D".equals(samplers.get("gtexture")) || "sampler2D".equals(samplers.get("tex")))) {
                fragmentStage.source = LodTexture.ALBEDO.matcher(fragmentStage.source).replaceAll("amethystLodAlbedo($1,");
                fragmentStage.lodTexture = true;
            }
            vertexStage.lodTexture = fragmentStage.lodTexture || fragmentStage.lodColor != null;
        }
        if (geometryStage != null) {
            geometryStage.scan(samplers, aliases);
        }
        // 3D textures are tiled 2D images here: their lookups go through functions that find the right tiles.
        // Custom images are real 1D, 2D or 3D images in Amethyst's storage set.
        var imageSamplers = STORAGE.get().samplers();
        for (var entry : samplers.entrySet()) {
            if (entry.getValue().equals("sampler3D") && !imageSamplers.containsKey(entry.getKey())) {
                vertexStage.source = volumeLookups(vertexStage.source, entry.getKey());
                fragmentStage.source = volumeLookups(fragmentStage.source, entry.getKey());
                if (geometryStage != null) {
                    geometryStage.source = volumeLookups(geometryStage.source, entry.getKey());
                }
            }
        }
        var structs = new HashMap<String, Integer>();
        structSizes(vertexStage.source, structs);
        structSizes(fragmentStage.source, structs);
        // The game's shader loader does not take structs between stages, so a struct varying becomes one varying
        // per member, copied in and out around the pack's main function.
        var members = new HashMap<String, List<String[]>>();
        structMembers(vertexStage.source, members);
        structMembers(fragmentStage.source, members);
        vertexStage.structs = members;
        fragmentStage.structs = members;
        // Varyings get locations by name, so both stages agree whatever order they declare them in.
        var slots = new TreeMap<String, Integer>();
        var names = new TreeMap<String, String>();
        vertexStage.outputs.forEach(names::putIfAbsent);
        fragmentStage.inputs.forEach(names::putIfAbsent);
        if (geometryStage != null) {
            geometryStage.inputs.forEach(names::putIfAbsent);
            geometryStage.outputs.forEach(names::putIfAbsent);
        }
        // Copies of the entries: removing from a TreeMap can move another key into the removed entry's node.
        for (var entry : names.entrySet().stream().map(e -> Map.entry(e.getKey(), e.getValue())).toList()) {
            var fields = members.get(entry.getValue());
            if (fields != null) {
                names.remove(entry.getKey());
                for (var field : fields) {
                    names.put(flatName(entry.getKey(), field[1]), field[0] + field[2]);
                }
            }
        }
        int next = 0;
        for (var entry : names.entrySet()) {
            slots.put(entry.getKey(), next);
            String type = entry.getValue();
            String base = type.contains("[") ? type.substring(0, type.indexOf('[')) : type;
            int size = slotSize(type);
            if (structs.containsKey(base)) {
                size = size * structs.get(base);
            }
            next += size;
        }
        int[] targets = mode == Mode.FINAL ? new int[] {0} : declaredTargets(fragment);
        if (targets == null) {
            targets = fragmentStage.defaultTargets();
        }
        boolean frontColor = vertexStage.source.contains("gl_FrontColor");
        // 4.50 allows what packs written for newer OpenGL use, such as built-in functions in constants.
        int glsl = Math.clamp(version, 450, 460);
        if (mode.terrainVertices() && !defines.contains("AMETHYST_RENDER_STAGE")) {
            // Iris's stage numbers: solid terrain 8, translucent terrain 17.
            defines = defines + "#define AMETHYST_RENDER_STAGE " + (mode == Mode.WATER ? 17 : 8) + "\n";
        }
        customs = needed(customs, samplers, vertexStage, geometryStage, fragmentStage);
        focusSampler(samplers, customs, vertexStage, geometryStage, fragmentStage);
        String header = header(defines, samplers, aliases, mode, customs, glsl);
        var bound = gameSamplers(samplers);
        String vertexOut = header + vertexStage.finish(slots, frontColor);
        String fragmentOut = header + fragmentStage.finish(slots, frontColor);
        var problems = new ArrayList<>(vertexStage.storageProblems);
        problems.addAll(fragmentStage.storageProblems);
        if (geometryStage != null) {
            problems.addAll(geometryStage.storageProblems);
            String geometryOut = header + geometryStage.finishGeometry(slots);
            String[] linked = forwardThroughGeometry(compactLocations(link(vertexOut, geometryOut, fragmentOut)));
            return new Program(linked[0], linked[2], new ArrayList<>(bound.keySet()), targets, bound,
                problems.isEmpty() ? null : String.join(", ", problems), linked[1]);
        }
        String[] linked = compactLocations(link(vertexOut, fragmentOut));
        return new Program(linked[0], linked[1], new ArrayList<>(bound.keySet()), targets, bound,
            problems.isEmpty() ? null : String.join(", ", problems));
    }

    /** The samplers the game binds: all but the custom images' samplers, which are in Amethyst's storage set. */
    private static Map<String, String> gameSamplers(Map<String, String> samplers) {
        var imageSamplers = STORAGE.get().samplers();
        var bound = new LinkedHashMap<String, String>();
        samplers.forEach((name, type) -> {
            if (!imageSamplers.containsKey(name)) {
                bound.put(name, type);
            }
        });
        return bound;
    }

    /**
     * Translates a compute program: the uniforms and samplers of a full-screen program, no inputs or outputs. The
     * program's {@code fragment} is the compute source.
     */
    static Program translateCompute(String source, String defines, List<Custom> customs, int version) {
        var customNames = new HashSet<String>();
        for (var custom : customs) {
            customNames.add(custom.name());
        }
        var samplers = new LinkedHashMap<String, String>();
        var aliases = new TreeSet<String>();
        var stage = new Stage(source, true, Mode.COMPUTE, customNames);
        stage.scan(samplers, aliases);
        var imageSamplers = STORAGE.get().samplers();
        for (var entry : samplers.entrySet()) {
            if (entry.getValue().equals("sampler3D") && !imageSamplers.containsKey(entry.getKey())) {
                stage.source = volumeLookups(stage.source, entry.getKey());
            }
        }
        var members = new HashMap<String, List<String[]>>();
        structMembers(stage.source, members);
        stage.structs = Map.of();
        int glsl = Math.clamp(version, 450, 460);
        customs = needed(customs, samplers, stage);
        focusSampler(samplers, customs, stage);
        String header = header(defines, samplers, aliases, Mode.COMPUTE, customs, glsl);
        var bound = gameSamplers(samplers);
        String out = explicitLevels(header + stage.finish(Map.of(), false));
        return new Program(null, out, new ArrayList<>(bound.keySet()), new int[0], bound,
            stage.storageProblems.isEmpty() ? null : String.join(", ", stage.storageProblems));
    }

    private static final Pattern IMPLICIT_TEXTURE = Pattern.compile("\\btexture(Offset)?\\s*\\(");

    /**
     * A compute program has no derivatives to pick a mip level from: OpenGL samples level 0 there, while in Vulkan
     * such a lookup is undefined and can lose the device. {@code texture} and {@code textureOffset} become
     * lookups at level 0 (or at the bias, when one is given).
     */
    private static final Pattern PLAIN_DECLARATION = Pattern.compile("(?m)^([ \\t]*)(?:(?:highp|mediump|lowp)\\s+)?"
        + "(float|int|uint|bool|[biu]?vec[234]|mat[234](?:x[234])?)[ \\t]+(\\w+(?:[ \\t]*,[ \\t]*\\w+)*)[ \\t]*;");

    /**
     * Gives every plain variable declared without a value, in a function or as a global, the value zero. OpenGL
     * drivers in practice start such variables at zero, and packs come to rely on it; in SPIR-V their value is
     * undefined, and garbage there turned into NaN in Eclipse's clouds. Struct and interface block members are left
     * alone, found by what opens the braces around them.
     */
    static String zeroInitialized(String source) {
        char[] masked = maskedCode(source);
        return initializeDeclarations(source, masked);
    }

    /** Keep source offsets and line breaks intact, so matches can be applied to the original shader. */
    private static char[] maskedCode(String source) {
        char[] masked = source.toCharArray();
        // Comments and preprocessor lines take no part in finding declarations or braces.
        for (int i = 0; i < masked.length; i++) {
            if (masked[i] == '/' && i + 1 < masked.length && masked[i + 1] == '/') {
                while (i < masked.length && masked[i] != '\n') {
                    masked[i++] = ' ';
                }
            } else if (masked[i] == '/' && i + 1 < masked.length && masked[i + 1] == '*') {
                while (i < masked.length && !(masked[i] == '*' && i + 1 < masked.length && masked[i + 1] == '/')) {
                    if (masked[i] != '\n') {
                        masked[i] = ' ';
                    }
                    i++;
                }
                if (i + 1 < masked.length) {
                    masked[i] = ' ';
                    masked[i + 1] = ' ';
                    i++;
                }
            } else if (masked[i] == '#' && (i == 0 || lineStart(masked, i))) {
                while (i < masked.length && masked[i] != '\n') {
                    // A directive continues on the next line after a backslash.
                    if (masked[i] == '\\' && i + 1 < masked.length && masked[i + 1] == '\n') {
                        masked[i++] = ' ';
                    }
                    masked[i++] = ' ';
                }
            }
        }
        return masked;
    }

    private static String initializeDeclarations(String source, char[] masked) {
        // Whether the innermost braces around each position hold code: a function body or anything inside one.
        boolean[] code = new boolean[masked.length];
        var stack = new ArrayDeque<Boolean>();
        for (int i = 0; i < masked.length; i++) {
            char c = masked[i];
            if (c == '{') {
                int back = i - 1;
                while (back >= 0 && Character.isWhitespace(masked[back])) {
                    back--;
                }
                boolean inCode = !stack.isEmpty() && stack.peek();
                stack.push(inCode || back >= 0 && masked[back] == ')');
            } else if (c == '}' && !stack.isEmpty()) {
                stack.pop();
            }
            code[i] = stack.isEmpty() || stack.peek();
        }
        var matcher = PLAIN_DECLARATION.matcher(new String(masked));
        var out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            if (!code[matcher.start(2)]) {
                continue;
            }
            String type = matcher.group(2);
            var names = new StringBuilder();
            for (String name : matcher.group(3).split(",")) {
                if (names.length() > 0) {
                    names.append(", ");
                }
                names.append(name.trim()).append(" = ").append(type).append("(0)");
            }
            out.append(source, last, matcher.start()).append(matcher.group(1)).append(type).append(' ').append(names)
                .append(';');
            last = matcher.end();
        }
        return last == 0 ? source : out.append(source, last, source.length()).toString();
    }

    private static boolean lineStart(char[] text, int index) {
        for (int i = index - 1; i >= 0 && text[i] != '\n'; i--) {
            if (!Character.isWhitespace(text[i])) {
                return false;
            }
        }
        return true;
    }

    static String explicitLevels(String source) {
        var matcher = IMPLICIT_TEXTURE.matcher(source);
        if (!matcher.find()) {
            return source;
        }
        String replaced = IMPLICIT_TEXTURE.matcher(source).replaceAll(match -> match.group(1) != null
            ? "amethystTextureOffsetL0(" : "amethystTextureL0(");
        var out = new StringBuilder();
        for (String[] type : new String[][] {{"sampler1D", "float", "vec4"}, {"sampler2D", "vec2", "vec4"},
                {"sampler3D", "vec3", "vec4"}, {"samplerCube", "vec3", "vec4"}, {"sampler2DArray", "vec3", "vec4"},
                {"isampler2D", "vec2", "ivec4"}, {"usampler2D", "vec2", "uvec4"}, {"isampler3D", "vec3", "ivec4"},
                {"usampler3D", "vec3", "uvec4"}, {"sampler2DShadow", "vec3", "float"}}) {
            String sampler = type[0];
            String coordinate = type[1];
            String result = type[2];
            out.append(result).append(" amethystTextureL0(").append(sampler).append(" s, ").append(coordinate)
                .append(" p) { return textureLod(s, p, 0.0); }\n");
            out.append(result).append(" amethystTextureL0(").append(sampler).append(" s, ").append(coordinate)
                .append(" p, float bias) { return textureLod(s, p, max(bias, 0.0)); }\n");
        }
        // An offset must be a constant expression where it is used, so this one is a macro.
        out.append("#define amethystTextureOffsetL0(s, p, o) textureLodOffset(s, p, 0.0, o)\n");
        // Sampler parameters need no declarations, so the helpers go right after #version and #extension.
        int at = 0;
        while (at < replaced.length()) {
            int end = replaced.indexOf('\n', at);
            String line = (end < 0 ? replaced.substring(at) : replaced.substring(at, end)).strip();
            if (!line.isEmpty() && !line.matches("#\\s*(version|extension)\\b.*")) {
                break;
            }
            at = end < 0 ? replaced.length() : end + 1;
        }
        return replaced.substring(0, at) + out + replaced.substring(at);
    }

    private static final Pattern WORK_GROUPS = Pattern.compile(
        "\\bconst\\s+ivec3\\s+workGroups\\s*=\\s*ivec3\\s*\\(([^;]*)\\)\\s*;");
    private static final Pattern WORK_GROUPS_RENDER = Pattern.compile(
        "\\bconst\\s+vec2\\s+workGroupsRender\\s*=\\s*vec2\\s*\\(([^;]*)\\)\\s*;");
    private static final Pattern OBJECT_DEFINE = Pattern.compile("(?m)^[ \\t]*#[ \\t]*define[ \\t]+(\\w+)[ \\t]+([^\\n]+)$");

    /** A compute program's {@code workGroups}, or null when it does not set them. */
    static int[] workGroups(String source) {
        double[] values = constant(source, WORK_GROUPS, 3);
        return values == null ? null : new int[] {(int) values[0], (int) values[1], (int) values[2]};
    }

    /** A compute program's {@code workGroupsRender}, or null when it does not set it. */
    static float[] workGroupsRender(String source) {
        double[] values = constant(source, WORK_GROUPS_RENDER, 2);
        return values == null ? null : new float[] {(float) values[0], (float) values[1]};
    }

    private static double[] constant(String source, Pattern pattern, int count) {
        var match = pattern.matcher(source);
        if (!match.find()) {
            return null;
        }
        var macros = new HashMap<String, String>();
        var defines = OBJECT_DEFINE.matcher(source.substring(0, match.start()));
        while (defines.find()) {
            macros.put(defines.group(1), defines.group(2).replaceAll("//.*", "").trim());
        }
        String text = match.group(1);
        for (int round = 0; round < 8; round++) {
            var words = Pattern.compile("\\b[A-Za-z_]\\w*\\b").matcher(text);
            var expanded = new StringBuilder();
            boolean changed = false;
            while (words.find()) {
                String value = macros.get(words.group());
                changed |= value != null;
                words.appendReplacement(expanded, Matcher.quoteReplacement(value != null ? "(" + value + ")"
                    : words.group()));
            }
            words.appendTail(expanded);
            text = expanded.toString();
            if (!changed) {
                break;
            }
        }
        var parts = text.split(",");
        double[] values = new double[count];
        try {
            for (int i = 0; i < count; i++) {
                values[i] = new Arithmetic(parts.length == 1 ? parts[0] : parts[i]).parse();
            }
        } catch (RuntimeException exception) {
            return null;
        }
        return values;
    }

    /** Numbers, + - * / and parentheses, with int() and float() casts, as work group sizes are written. */
    private static final class Arithmetic {
        private final String text;
        private int at;

        Arithmetic(String text) {
            this.text = text.replaceAll("\\b(?:int|float|uint)\\s*(?=\\()", "").replaceAll("(?<=\\d)[uUfF]\\b", "");
        }

        double parse() {
            double value = sum();
            skip();
            if (at != text.length()) {
                throw new IllegalArgumentException(text);
            }
            return value;
        }

        private double sum() {
            double value = product();
            while (true) {
                skip();
                if (take('+')) {
                    value += product();
                } else if (take('-')) {
                    value -= product();
                } else {
                    return value;
                }
            }
        }

        private double product() {
            double value = unary();
            while (true) {
                skip();
                if (take('*')) {
                    value *= unary();
                } else if (take('/')) {
                    value /= unary();
                } else {
                    return value;
                }
            }
        }

        private double unary() {
            skip();
            if (take('-')) {
                return -unary();
            }
            if (take('(')) {
                double value = sum();
                skip();
                if (!take(')')) {
                    throw new IllegalArgumentException(text);
                }
                return value;
            }
            int start = at;
            while (at < text.length() && (Character.isDigit(text.charAt(at)) || text.charAt(at) == '.')) {
                at++;
            }
            return Double.parseDouble(text.substring(start, at));
        }

        private void skip() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }

        private boolean take(char wanted) {
            if (at < text.length() && text.charAt(at) == wanted) {
                at++;
                return true;
            }
            return false;
        }
    }

    /** The macro holding a 3D texture's layout in its 2D image, which the renderer defines. */
    static String volumeLayout(String sampler) {
        return "AMETHYST3D_" + sampler;
    }

    /**
     * The layout macro's value: the volume's width, height and depth, and the tiles per row of the image, with
     * bit 16 set for clamped edges and bit 17 for nearest filtering. Each slice is one tile with a one-texel
     * border copied from the opposite edge, or the same edge when clamped, so filtering within a slice is exact.
     */
    static String volumeLayoutValue(int width, int height, int depth, int columns, boolean clamp, boolean nearest) {
        return "ivec4(" + width + ", " + height + ", " + depth + ", " + (columns | (clamp ? 0x10000 : 0)
            | (nearest ? 0x20000 : 0)) + ")";
    }

    private static String volumeLookups(String source, String sampler) {
        // Lookups through a macro that names the sampler, such as #define SCATTERING_LUT depthtex0, count too.
        var names = new LinkedHashSet<String>();
        names.add(sampler);
        for (int round = 0; round < 4; round++) {
            for (String name : List.copyOf(names)) {
                var alias = Pattern.compile("(?m)^[ \\t]*#define[ \\t]+(\\w+)[ \\t]+" + Pattern.quote(name) + "[ \\t]*(?://.*)?$")
                    .matcher(source);
                while (alias.find()) {
                    names.add(alias.group(1));
                }
            }
        }
        for (String name : names) {
            source = source.replaceAll("\\b(texture3DLod|texture3D|textureLod|textureGrad|texelFetch3D|texelFetch|textureSize|texture)"
                + "\\s*\\(\\s*" + Pattern.quote(name) + "\\s*,", "amethyst3D_$1(" + name + ", " + volumeLayout(sampler) + ",");
        }
        return source;
    }

    private static final String VOLUME_FUNCTIONS = """
        vec4 amethyst3D_slice(sampler2D s, ivec4 l, vec2 uv, int z) {
            int columns = max(l.w & 0xffff, 1);
            ivec2 tile = ivec2(z % columns, z / columns);
            vec2 texel = vec2(tile * (l.xy + 2) + 1) + uv * vec2(l.xy);
            return textureLod(s, texel / vec2(textureSize(s, 0)), 0.0);
        }
        vec4 amethyst3D_texture(sampler2D s, ivec4 l, vec3 c) {
            bool clamped = (l.w & 0x10000) != 0;
            vec3 p = clamped ? clamp(c, 0.0, 1.0) : fract(c);
            if ((l.w & 0x20000) != 0) {
                return amethyst3D_slice(s, l, p.xy, clamp(int(p.z * float(l.z)), 0, l.z - 1));
            }
            float z = p.z * float(l.z) - 0.5;
            float below = floor(z);
            int a = int(below);
            int b = a + 1;
            if (clamped) {
                a = clamp(a, 0, l.z - 1);
                b = clamp(b, 0, l.z - 1);
            } else {
                a = a < 0 ? a + l.z : a;
                b = b >= l.z ? b - l.z : b;
            }
            return mix(amethyst3D_slice(s, l, p.xy, a), amethyst3D_slice(s, l, p.xy, b), z - below);
        }
        vec4 amethyst3D_texture(sampler2D s, ivec4 l, vec3 c, float bias) { return amethyst3D_texture(s, l, c); }
        vec4 amethyst3D_textureLod(sampler2D s, ivec4 l, vec3 c, float lod) { return amethyst3D_texture(s, l, c); }
        vec4 amethyst3D_textureGrad(sampler2D s, ivec4 l, vec3 c, vec3 dx, vec3 dy) { return amethyst3D_texture(s, l, c); }
        vec4 amethyst3D_texelFetch(sampler2D s, ivec4 l, ivec3 p, int lod) {
            int columns = max(l.w & 0xffff, 1);
            p = clamp(p, ivec3(0), l.xyz - 1);
            return texelFetch(s, ivec2(p.z % columns, p.z / columns) * (l.xy + 2) + 1 + p.xy, 0);
        }
        ivec3 amethyst3D_textureSize(sampler2D s, ivec4 l, int lod) { return max(l.xyz >> lod, ivec3(1)); }
        #define amethyst3D_texture3D amethyst3D_texture
        #define amethyst3D_texture3DLod amethyst3D_textureLod
        #define amethyst3D_texelFetch3D amethyst3D_texelFetch
        """;

    private static final Pattern STRUCT = Pattern.compile("\\bstruct\\s+(\\w+)\\s*\\{([^}]*)\\}");
    private static final Pattern MEMBER = Pattern.compile("(\\w+)\\s+([\\w\\s,\\[\\]]+);");

    /** The name of one member of a struct varying once it is flattened. */
    static String flatName(String varying, String member) {
        return "amethystS_" + varying + "_" + member;
    }

    /** The members of each struct whose members are all plain values: type, name and array suffix. */
    private static void structMembers(String source, Map<String, List<String[]>> found) {
        var match = STRUCT.matcher(source);
        while (match.find()) {
            var fields = new ArrayList<String[]>();
            boolean plain = true;
            var body = match.group(2).replaceAll("//[^\\n]*", "").replaceAll("(?s)/\\*.*?\\*/", "");
            var each = MEMBER.matcher(body);
            while (each.find()) {
                String type = each.group(1);
                plain &= PLAIN_TYPE.matcher(type).matches();
                for (String declarator : each.group(2).split(",")) {
                    declarator = declarator.trim();
                    String array = declarator.contains("[") ? declarator.substring(declarator.indexOf('[')).trim() : "";
                    String name = declarator.contains("[") ? declarator.substring(0, declarator.indexOf('[')).trim()
                        : declarator;
                    fields.add(new String[] {type, name, array});
                }
            }
            if (plain && !fields.isEmpty()) {
                found.put(match.group(1), fields);
            }
        }
    }

    /** Locations each struct type takes as a varying: one or more per member. */
    private static void structSizes(String source, Map<String, Integer> sizes) {
        var match = STRUCT.matcher(source);
        while (match.find()) {
            int total = 0;
            var members = MEMBER.matcher(match.group(2));
            while (members.find()) {
                String type = members.group(1);
                for (String declarator : members.group(2).split(",")) {
                    String array = declarator.contains("[") ? declarator.substring(declarator.indexOf('[')) : "";
                    int size = slotSize(type + array);
                    total += sizes.containsKey(type) ? size * sizes.get(type) : size;
                }
            }
            sizes.put(match.group(1), Math.max(1, total));
        }
    }

    /** Locations a varying takes; {@code type} may end in an array size such as {@code vec3[4]}. */
    private static int slotSize(String type) {
        int count = 1;
        int open = type.indexOf('[');
        if (open >= 0) {
            String size = type.substring(open + 1, type.indexOf(']', open)).trim();
            try {
                count = Integer.parseInt(size);
            } catch (NumberFormatException exception) {
                // A size given by a macro: leave room for a fair number.
                count = 8;
            }
            type = type.substring(0, open);
        }
        int columns = 1;
        if (type.startsWith("mat") || type.startsWith("dmat")) {
            String shape = type.substring(type.indexOf("mat") + 3);
            columns = shape.charAt(0) - '0';
        }
        return columns * count;
    }

    private static String header(String defines, Map<String, String> samplers, Set<String> aliases, Mode mode,
            List<Custom> customs, int version) {
        var out = new StringBuilder();
        out.append("#version ").append(version).append("\n#extension GL_ARB_separate_shader_objects : require\n");
        out.append(defines == null ? "" : defines).append('\n');
        out.append("#ifndef AMETHYST_ALPHA_REF\n#define AMETHYST_ALPHA_REF 0.1\n#endif\n");
        out.append("layout(std140) uniform ").append(BLOCK).append(" {\n");
        int pad = 0;
        for (var uniform : UNIFORMS) {
            out.append("    ").append(uniform[0]).append(" amethystF_").append(uniform[1]).append(";\n");
            if (uniform[0].equals("vec3")) {
                out.append("    float amethystPad").append(pad++).append(";\n");
            }
        }
        out.append("};\n");
        if (mode.drawTransforms()) {
            out.append("""
                layout(std140) uniform Globals {
                    ivec3 amethystCameraBlockPos;
                    float amethystGlintAlpha;
                    vec3 amethystCameraOffset;
                    float amethystGameTime;
                    vec2 amethystScreenSize;
                    int amethystMenuBlurRadius;
                    int amethystUseRgss;
                };
                layout(std140) uniform DynamicTransforms {
                    mat4 amethystEntityModelViewMat;
                    mat4 amethystTextureMat;
                    vec4 amethystColorModulator;
                    vec3 amethystModelOffset;
                };
                layout(std140) uniform Projection {
                    mat4 amethystProjMat;
                };
                """);
        }
        if (mode.entityVertices()) {
            out.append("""
                // Per draw: entityId, blockEntityId, currentRenderedItemId and renderStage.
                layout(std140) uniform AmethystDraw {
                    ivec4 amethystDrawIds;
                    // x: 1 when the texture matrix is the glint's, which the game draws in the same draw.
                    ivec4 amethystDrawFlags;
                };
                """);
        }
        if (mode.terrainVertices()) {
            // The game's own blocks, with member names no pack would use.
            out.append("""
                layout(std140) uniform Globals {
                    ivec3 amethystCameraBlockPos;
                    float amethystGlintAlpha;
                    vec3 amethystCameraOffset;
                    float amethystGameTime;
                    vec2 amethystScreenSize;
                    int amethystMenuBlurRadius;
                    int amethystUseRgss;
                };
                layout(std140) uniform TerrainUniform {
                    mat4 amethystModelViewMat;
                    ivec2 amethystTextureSize;
                };
                layout(std140) uniform Projection {
                    mat4 amethystProjMat;
                };
                """);
        }
        boolean volumes = false;
        for (var entry : samplers.entrySet()) {
            String type = entry.getValue();
            String sampler = entry.getKey();
            Integer image = STORAGE.get().samplers().get(sampler);
            if (image != null) {
                out.append("layout(set = ").append(PackStorage.SET).append(", binding = ")
                    .append(PackStorage.CUSTOM_SAMPLERS + image).append(") uniform ").append(type).append(' ')
                    .append(sampler).append(";\n");
                continue;
            }
            if (type.equals("sampler3D")) {
                volumes = true;
                out.append("#ifndef ").append(volumeLayout(sampler)).append("\n#define ").append(volumeLayout(sampler))
                    .append(" ivec4(1, 1, 1, 1)\n#endif\n");
            }
            out.append("uniform ").append(type.equals("sampler2DShadow") || type.equals("sampler3D") ? "sampler2D" : type)
                .append(' ').append(sampler).append(";\n");
        }
        if (samplers.containsKey(FOCUS_SAMPLER)) {
            out.append("#define amethystF_centerDepthSmooth (texelFetch(").append(FOCUS_SAMPLER)
                .append(", ivec2(0), 0).r)\n");
        }
        if (samplers.containsKey(SMOOTH_SAMPLER)) {
            out.append("float amethystSmoothed(int at) { return texelFetch(").append(SMOOTH_SAMPLER)
                .append(", ivec2(at, 0), 0).r; }\n");
        }
        // Only names a program declares itself are renamed, since words like "shadow" are common variable names.
        for (var alias : aliases) {
            out.append("#define ").append(alias).append(' ').append(ALIASES.get(alias)).append('\n');
        }
        out.append("""
            #define texture2D texture
            #define texture3D texture
            #define texture2DLod textureLod
            #define texture2DLodARB textureLod
            #define texture2DGrad textureGrad
            #define texture2DGradARB textureGrad
            #define texture2DProj textureProj
            #define texelFetch2D texelFetch
            #define shadow2D(s, c) vec4(amethystShade(s, (c).xy, (c).z))
            #define shadow2DLod(s, c, l) vec4(amethystShade(s, (c).xy, (c).z))
            #define sampler2DShadow sampler2D
            // Iris's shadow depth is fixed point, so OpenGL clamps the reference to 0..1 before comparing: a point past
            // the far plane is lit where nothing was drawn, as it is there.
            float amethystRef(float z) { return clamp(z, 0.0, 1.0); }
            // As the graphics card compares for a shadow sampler: the four nearest texels each, then blended. With only
            // the nearest one, packs that spread their samples with noise (Photon) had shadow edges that shimmered.
            float amethystShade(sampler2D s, vec2 p, float z) {
                vec2 size = vec2(textureSize(s, 0)), at = p * size - 0.5, part = fract(at);
                vec4 lit = step(vec4(amethystRef(z)), textureGather(s, (floor(at) + 1.0) / size));
                return mix(mix(lit.w, lit.z, part.x), mix(lit.x, lit.y, part.x), part.y);
            }
            #define gl_VertexID gl_VertexIndex
            float amethystShadow_texture(sampler2D s, vec3 c) { return amethystShade(s, c.xy, c.z); }
            vec4 amethystShadow_texture(sampler2D s, vec2 c) { return texture(s, c); }
            vec4 amethystShadow_textureLod(sampler2D s, vec2 c, float l) { return textureLod(s, c, l); }
            float amethystShadow_texture(sampler2D s, vec4 c) { return amethystShade(s, c.xy / c.w, c.z / c.w); }
            float amethystShadow_textureLod(sampler2D s, vec3 c, float l) { return amethystShade(s, c.xy, c.z); }
            #define amethystShadow_textureOffset(s, c, o) amethystShade(s, (c).xy + vec2(o) / vec2(textureSize(s, 0)), (c).z)
            #define amethystShadow_textureLodOffset(s, c, l, o) amethystShade(s, (c).xy + vec2(o) / vec2(textureSize(s, 0)), (c).z)
            #define amethystShadow_texture2D amethystShadow_texture
            #define amethystShadow_texture2DLod amethystShadow_textureLod
            #define amethystShadow_shadow2D(s, c) vec4(amethystShadow_texture(s, c))
            #define amethystShadow_shadow2DLod(s, c, l) vec4(amethystShadow_textureLod(s, c, l))
            const mat4 amethystOrtho = mat4(2.0, 0.0, 0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -1.0, -1.0, 0.0, 1.0);
            """);
        if (volumes) {
            out.append(VOLUME_FUNCTIONS);
        }
        var known = new HashSet<String>();
        for (var uniform : UNIFORMS) {
            known.add(uniform[1]);
        }
        // Custom values are globals initialized ahead of the pack's own, so a pack's global initializers, which run
        // before anything in main, already see them.
        for (var value : customs) {
            if (known.contains(value.name())) {
                continue;
            }
            out.append(value.type()).append(" amethystC_").append(value.name()).append(" = ").append(value.expression())
                .append(";\n");
        }
        return out.toString();
    }

    /** One texel for each smooth() of the pack's custom uniforms, from the frame before the one drawn. */
    static final String SMOOTH_SAMPLER = "amethystSmoothHistory";
    static final String SMOOTH_TARGET = "amethystSmoothTarget";
    static final int MAX_SMOOTHED = 64;

    /** How many smooth() values a pack has. */
    static int smoothed(List<Custom> customs) {
        return (int) customs.stream().filter(value -> value.name().startsWith(SMOOTH_TARGET)).count();
    }

    /** Moves each value toward its target; a new history, one texel wide, starts at the target, as in Iris. */
    static Program smoothing(String defines, List<Custom> customs) {
        var source = new StringBuilder("uniform float frameTime;\nuniform sampler2D amethystPreviousSmooth;\nvoid main() {\n"
            + "    int at = int(gl_FragCoord.x);\n    vec3 target = vec3(0.0);\n");
        for (int i = 0; i < smoothed(customs); i++) {
            source.append("    if (at == ").append(i).append(") target = amethystC_").append(SMOOTH_TARGET).append(i).append(";\n");
        }
        source.append("""
                float last = texelFetch(amethystPreviousSmooth, ivec2(at, 0), 0).r, half = 0.1 * (target.x > last ? target.y : target.z);
                bool fresh = textureSize(amethystPreviousSmooth, 0).x == 1 || half <= 0.0 || isnan(last) || isinf(last);
                gl_FragData[0] = vec4(fresh ? target.x : mix(target.x, last, exp2(-max(frameTime, 0.0) / half)), 0.0, 0.0, 1.0);
            }
            """.replace("half", "amethystHalf"));
        return translate(null, source.toString(), defines, Mode.FULLSCREEN, customs, 330);
    }

    /**
     * The custom values a program needs: those its source names, and what these are made of. Only programs that need a
     * smoothed one then read the texture of those.
     */
    private static List<Custom> needed(List<Custom> customs, Map<String, String> samplers, Stage... stages) {
        var wanted = new HashSet<String>();
        for (var stage : stages) {
            if (stage == null) continue;
            if (stage.source.contains("##")) customs.forEach(value -> wanted.add(value.name()));
            var words = WORD.matcher(stage.source);
            while (words.find()) wanted.add(words.group().startsWith("amethystC_") ? words.group().substring(10) : words.group());
        }
        var kept = new ArrayList<Custom>();
        for (int i = customs.size() - 1; i >= 0; i--) {
            var value = customs.get(i);
            if (!wanted.contains(value.name())) continue;
            kept.addFirst(value);
            var words = WORD.matcher(value.expression());
            while (words.find()) if (words.group().startsWith("amethystC_")) wanted.add(words.group().substring(10));
        }
        if (kept.stream().anyMatch(value -> value.expression().contains("amethystSmoothed("))) {
            samplers.put(SMOOTH_SAMPLER, "sampler2D");
        }
        return kept;
    }

    private static final Pattern WORD = Pattern.compile("[A-Za-z_]\\w*");

    // The UBO member remains for binary compatibility; only programs that actually read it
    // bind the scalar R32 focus history. Unused shared-include declarations need no descriptor.
    static final String FOCUS_SAMPLER = "amethystFocusHistory";
    private static void focusSampler(Map<String,String> samplers, List<Custom> customs, Stage... stages) {
        for (var stage : stages) {
            if (stage != null && stage.frameNames.contains("centerDepthSmooth")
                    && (stage.source.contains("centerDepthSmooth") || stage.source.contains("##"))) {
                samplers.put(FOCUS_SAMPLER, "sampler2D");
                return;
            }
        }
        // Custom expressions, currently emitted before the pack body, use the translated UBO name.
        if (customs.stream().anyMatch(value -> value.expression().contains("amethystF_centerDepthSmooth"))) {
            samplers.put(FOCUS_SAMPLER, "sampler2D");
        }
    }

    /** Java regex semantics, with a cheap required literal check before the expensive match. */
    private static String replaceRequired(String text, String literal, String regex, String replacement) {
        return text.contains(literal) ? text.replaceAll(regex, replacement) : text;
    }

    /** One stage's source and what it declares. */
    private static final class Stage {
        final boolean fragment;
        final Mode mode;
        final Set<String> customs;
        String source;
        final Map<String, String> inputs = new LinkedHashMap<>();
        final Map<String, String> outputs = new LinkedHashMap<>();
        final List<String[]> fragmentOutputs = new ArrayList<>();
        final List<String> globals = new ArrayList<>();
        final List<String> setup = new ArrayList<>();
        /** Frame values this stage declares as uniforms; only these names are mapped to the frame block. */
        final Set<String> frameNames = new LinkedHashSet<>();
        /** Custom values this stage declares as uniforms. */
        final Set<String> customNames = new LinkedHashSet<>();
        /** Structs that are flattened when used as varyings, by type name. */
        Map<String, List<String[]>> structs = Map.of();
        /** Copies between flattened struct varyings and the struct variables the pack's code uses. */
        final List<String> structCopies = new ArrayList<>();
        /** Images and buffers the stage declares that Amethyst has nothing for. */
        final List<String> storageProblems = new ArrayList<>();
        /** A geometry program: its varyings are arrays in and plain values out. */
        boolean geometry;
        /** A vertex program a geometry program follows: it leaves gl_Position as the pack wrote it. */
        boolean geometryFollows;
        boolean lodTexture;
        boolean cutout;
        /** Whether distant faces leave out chunks the game has begun to draw; needs a value of its own per vertex. */
        boolean handsOver;
        /** Whether it reads entityColor, the red of a hurt mob or the white of a creeper about to explode. */
        boolean overlay;
        String lodColor;

        Stage(String source, boolean fragment, Mode mode, Set<String> customs) {
            this.fragment = fragment;
            this.mode = mode;
            this.customs = customs;
            source = EXTENSION.matcher(VERSION.matcher(source).replaceAll("")).replaceAll("");
            // RenderPearl binds the vertex attribute by name. Keep the pack's own line width
            // (e.g. IterationT) separate from the game's attribute, including the pack's uses of it.
            if (!fragment && mode == Mode.LINE && source.contains("LineWidth")
                    && Pattern.compile("\\b(?:const\\s+float|define)\\s+LineWidth\\b").matcher(source).find()) {
                source = source.replaceAll("\\bLineWidth\\b", "amethystPackLineWidth");
            }
            if (source.contains("texture") && TEXTURE_SAMPLER.matcher(source).find()) {
                // "texture" is a function in modern GLSL, so the old sampler name moves to Iris's newer one.
                source = source.replaceAll("\\btexture\\b(?!\\s*\\()", "gtexture");
            }
            // "sampler" is a type in Vulkan GLSL, but some packs name parameters that way.
            if (source.contains("sampler")) source = source.replaceAll("\\bsampler\\b", "amethystSamplerArg");
            source = storageDeclarations(source, storageProblems);
            // Shadow samplers are plain samplers here, so their lookups compare depth by hand.
            var shadowNames = new HashSet<String>();
            var shadowMatcher = Pattern.compile("\\bsampler2DShadow\\s+(\\w+)").matcher(source);
            while (shadowMatcher.find()) {
                shadowNames.add(shadowMatcher.group(1));
            }
            for (String name : shadowNames) {
                source = source.replaceAll("\\b(texture|textureLod|textureOffset|textureLodOffset|texture2D|texture2DLod|shadow2D|shadow2DLod)\\s*\\(\\s*"
                    + name + "\\b", "amethystShadow_$1(" + name);
            }
            this.source = source;
        }

        void scan(Map<String, String> samplers, Set<String> aliases) {
            var known = new HashSet<String>();
            for (var uniform : UNIFORMS) {
                known.add(uniform[1]);
            }
            // Uniform declarations are removed; samplers and frame values are declared again in the header.
            var uniforms = UNIFORM.matcher(source);
            var kept = new StringBuilder();
            while (uniforms.find()) {
                String type = uniforms.group(1);
                for (String declarator : uniforms.group(2).split(",")) {
                    String name = declarator.replaceAll("\\[.*", "").replaceAll("=.*", "").trim();
                    if (name.isEmpty()) {
                        continue;
                    }
                    if (type.startsWith("sampler") || type.startsWith("usampler") || type.startsWith("isampler")) {
                        samplers.putIfAbsent(ALIASES.getOrDefault(name, name), type);
                        if (ALIASES.containsKey(name)) {
                            aliases.add(name);
                        }
                    } else if (known.contains(name)) {
                        frameNames.add(name);
                    } else if (customs.contains(name)) {
                        customNames.add(name);
                    } else {
                        String value = uniformDefault(name, type);
                        if (value != null) {
                            setup.add(type + " " + name + " = " + value + ";");
                        } else {
                            globals.add(type + " " + name + (type.equals("bool") ? " = false" : " = " + type + "(0)") + ";");
                        }
                    }
                }
                uniforms.appendReplacement(kept, "");
            }
            uniforms.appendTail(kept);
            source = kept.toString();
            // "varying vec2 a, b;" becomes one declaration per name.
            if (source.contains(",")) source = MULTI_VARYING.matcher(source).replaceAll(match -> {
                var out = new StringBuilder();
                for (String name : match.group(2).split(",")) {
                    out.append(match.group(1)).append(' ').append(name.trim()).append(";\n");
                }
                return Matcher.quoteReplacement(out.toString());
            });
            var varyings = VARYING.matcher(source);
            var rewritten = new StringBuilder();
            while (varyings.find()) {
                String qualifiers = varyings.group(1);
                String kind = varyings.group(2);
                String type = varyings.group(3);
                String name = varyings.group(4);
                String array = varyings.group(5) == null ? "" : varyings.group(5);
                String replacement;
                boolean input = kind.equals("in") || kind.equals("attribute") || kind.equals("varying") && fragment;
                if (geometry) {
                    // Inputs are arrays with one element per vertex of the primitive; their slots are the vertex
                    // program's outputs of the same name.
                    if (input) {
                        inputs.put(name, type);
                    } else {
                        outputs.put(name, type + array);
                    }
                    replacement = "@@G" + (input ? "IN " : "OUT ") + qualifiers + "|" + type + "|" + name + "|"
                        + array + "@@";
                } else if (!fragment && input) {
                    replacement = "";
                    setup.add(type + " " + name + array + " = " + attribute(name, type) + ";");
                } else if (fragment && !input) {
                    fragmentOutputs.add(new String[] {type, name, varyings.group(0)});
                    replacement = "@@OUT" + (fragmentOutputs.size() - 1) + "@@";
                } else if (input) {
                    inputs.put(name, type + array);
                    replacement = "@@IN " + qualifiers + "|" + type + "|" + name + "|" + array + "@@";
                } else {
                    outputs.put(name, type + array);
                    replacement = "@@OUT_V " + qualifiers + "|" + type + "|" + name + "|" + array + "@@";
                }
                varyings.appendReplacement(rewritten, Matcher.quoteReplacement(replacement));
            }
            varyings.appendTail(rewritten);
            source = rewritten.toString();
        }

        /** Values for uniforms Iris sets that the frame block does not hold. */
        private String uniformDefault(String name, String type) {
            boolean terrain = mode.world();
            String view = viewMatrix();
            String projection = projectionMatrix();
            return switch (name) {
                case "modelViewMatrix" -> terrain ? view : "mat4(1.0)";
                case "modelViewMatrixInverse" -> terrain ? view + "Inverse" : "mat4(1.0)";
                case "projectionMatrix" -> terrain ? projection : "amethystOrtho";
                case "projectionMatrixInverse" -> terrain ? projection + "Inverse" : "inverse(amethystOrtho)";
                case "normalMatrix" -> terrain ? "mat3(" + view + ")" : "mat3(1.0)";
                case "textureMatrix" -> "mat4(1.0)";
                case "atlasSize" -> mode.terrainVertices() ? type + "(amethystTextureSize)" : type + "(1024)";
                case "alphaTestRef" -> "AMETHYST_ALPHA_REF";
                case "entityColor" -> {
                    overlay = mode.entityVertices() && mode.layout() == Mode.Layout.ENTITY && !mode.glint()
                        && type.equals("vec4");
                    yield overlay ? "amethystEntityColor" : type + "(0)";
                }
                case "entityId" -> mode.entityVertices() ? type + "(amethystDrawIds.x)" : type + "(-1)";
                case "blockEntityId" -> mode.entityVertices() ? type + "(amethystDrawIds.y)" : type + "(-1)";
                case "currentRenderedItemId" -> mode.entityVertices() ? type + "(amethystDrawIds.z)" : type + "(-1)";
                case "renderStage" -> mode.entityVertices() ? type + "(amethystDrawIds.w)"
                    // A terrain program drawing one layer is told which with AMETHYST_RENDER_STAGE.
                    : mode.terrainVertices() ? type + "(AMETHYST_RENDER_STAGE)"
                    : type + "(" + (mode == Mode.SKY ? 1 : terrain ? 8 : 0) + ")";
                case "playerMood", "constantMood" -> type + "(0)";
                case "eyeBrightnessFloat" -> "vec2(amethystF_eyeBrightness)";
                default -> null;
            };
        }

        /** The vertex's texture coordinate; entities may move theirs with a texture matrix. */
        private String uv() {
            return mode.entityVertices() ? "amethystUv0()" : "UV0";
        }

        private String viewMatrix() {
            return mode.shadow() ? "amethystF_shadowModelView" : "amethystF_gbufferModelView";
        }

        private String projectionMatrix() {
            return mode.shadow() ? "amethystF_shadowProjection" : mode.dh() ? "amethystF_dhProjection"
                : "amethystF_gbufferProjection";
        }

        private String attribute(String name, String type) {
            if (!mode.world()) {
                if (name.equals("vaPosition")) {
                    return "vec3(" + FULLSCREEN_UV + ".xy, 0.0)";
                }
                if (name.equals("vaUV0") || name.equals("mc_midTexCoord")) {
                    return convert(FULLSCREEN_UV, "vec4", type);
                }
                if (name.equals("vaColor")) {
                    return type + "(1.0)";
                }
                return type + "(0)";
            }
            return switch (name) {
                case "vaPosition" -> convert("amethystModel", "vec3", type);
                case "vaColor" -> convert("amethystColor", "vec4", type);
                case "vaUV0" -> convert(uv(), "vec2", type);
                case "vaUV1" -> mode.entityVertices() ? convert("vec2(UV1)", "vec2", type)
                    : type + "(0, 10" + (type.endsWith("4") ? ", 0, 0" : type.endsWith("3") ? ", 0" : "") + ")";
                case "vaUV2" -> convert("vec2(UV2)", "vec2", type);
                case "vaNormal" -> convert("amethystNormal", "vec3", type);
                case "mc_midTexCoord" -> convert(mode.terrainVertices() ? "amethystMidUv()" : uv(), "vec2", type);
                case "at_tangent" -> convert("amethystTangent", "vec4", type);
                // From the vertex to its block's center, in 64ths of a block, as in Iris.
                case "at_midBlock" -> mode.terrainVertices()
                    ? convert("vec4((amethystBlockOf() + 0.5 - Position) * 64.0, 0.0)", "vec4", type) : type + "(0)";
                case "mc_Entity" -> convert("vec4(amethystBlockId(), 0.0, 0.0, 0.0)", "vec4", type);
                default -> type + "(0)";
            };
        }

        private static String convert(String value, String from, String to) {
            if (from.equals(to)) {
                return value;
            }
            int have = size(from);
            int want = size(to);
            String base = to.startsWith("i") ? "ivec" : "vec";
            if (want == 1) {
                return to + "((" + value + ").x)";
            }
            if (want <= have) {
                return to + "((" + value + ")." + "xyzw".substring(0, want) + ")";
            }
            var out = new StringBuilder(base + want + "(" + value);
            for (int i = have; i < want; i++) {
                out.append(i == 3 ? ", 1" : ", 0");
            }
            return out.append(")").toString();
        }

        private static int size(String type) {
            char last = type.charAt(type.length() - 1);
            return Character.isDigit(last) ? last - '0' : 1;
        }

        /** The buffers a program without a DRAWBUFFERS comment writes: every gl_FragData index up to the highest. */
        int[] defaultTargets() {
            int highest = 0;
            var frag = FRAG_DATA.matcher(source);
            while (frag.find()) {
                highest = Math.max(highest, Integer.parseInt(frag.group(1)));
            }
            for (int i = 0; i < fragmentOutputs.size(); i++) {
                var explicit = Pattern.compile("location\\s*=\\s*(\\d+)").matcher(fragmentOutputs.get(i)[2]);
                highest = Math.max(highest, explicit.find() ? Integer.parseInt(explicit.group(1)) : i);
            }
            int[] targets = new int[highest + 1];
            for (int i = 0; i < targets.length; i++) {
                targets[i] = i;
            }
            return targets;
        }

        /** Declares a struct varying as a plain variable plus one varying per member. */
        private String flatten(String qualifiers, String type, String name, boolean input,
                Map<String, Integer> slots) {
            var out = new StringBuilder(type + " " + name + ";");
            for (var field : structs.get(type)) {
                String flat = flatName(name, field[1]);
                Integer slot = slots.get(flat);
                if (slot == null) {
                    continue;
                }
                // Integers can only cross between stages unblended.
                String kind = qualifiers.contains("flat") || field[0].startsWith("i") || field[0].startsWith("u")
                    || field[0].startsWith("b") ? "flat " : qualifiers;
                out.append(" layout(location = ").append(slot).append(") ").append(kind).append(input ? "in " : "out ")
                    .append(field[0].startsWith("b") ? field[0].replace("bvec", "ivec").replace("bool", "int") : field[0])
                    .append(' ').append(flat).append(field[2])
                    .append(';');
                boolean array = !field[2].isEmpty();
                String stored = field[0].startsWith("b") ? field[0].replace("bvec", "ivec").replace("bool", "int")
                    : field[0];
                structCopies.add(input ? "    " + name + "." + field[1] + " = " + (array ? flat : field[0] + "("
                    + flat + ")") + ";" : "    " + flat + " = " + (array ? name + "." + field[1] : stored + "("
                    + name + "." + field[1] + ")") + ";");
            }
            return out.toString();
        }

        /**
         * Finishes a geometry program. Each vertex it emits is placed as the vertex program places vertices without a
         * geometry program, from the input vertex nearest to it; Amethyst's own varyings come from that vertex too.
         */
        String finishGeometry(Map<String, Integer> slots) {
            var out = new StringBuilder();
            String body = source;
            // The input primitive comes first: gl_in is sized by it.
            var primitive = GEOMETRY_INPUT_LAYOUT.matcher(body);
            if (primitive.find()) {
                out.append(primitive.group().trim()).append('\n');
                body = primitive.replaceFirst("");
            }
            for (var name : frameNames) {
                out.append("#define ").append(name).append(" amethystF_").append(name).append('\n');
            }
            for (var name : customNames) {
                out.append("#define ").append(name).append(" amethystC_").append(name).append('\n');
            }
            for (var global : globals) {
                out.append(global).append('\n');
            }
            body = Pattern.compile("@@G(IN|OUT) ([^|]*)\\|(\\w+)\\|(\\w+)\\|([^@]*)@@").matcher(body).replaceAll(match -> {
                boolean input = match.group(1).equals("IN");
                String type = match.group(3);
                String qualifiers = match.group(2);
                boolean integer = type.startsWith("i") || type.startsWith("u") || type.startsWith("b");
                if (integer && !qualifiers.contains("flat")) {
                    qualifiers = "flat " + qualifiers;
                }
                Integer slot = slots.get(match.group(4));
                return Matcher.quoteReplacement("layout(location = " + slot + ") " + qualifiers + (input ? "in " : "out ")
                    + type + " " + match.group(4) + (input ? "[]" : match.group(5)) + ";");
            });
            var mapped = new TreeSet<String>(frameNames);
            mapped.addAll(customNames);
            if (!mapped.isEmpty() && body.contains("define")) {
                body = REDEFINE.matcher(body).replaceAll(match -> mapped.contains(match.group(2))
                    ? Matcher.quoteReplacement(match.group(1) + "#undef " + match.group(2) + "\n" + match.group(0))
                    : Matcher.quoteReplacement(match.group(0)));
            }
            if (body.contains("const")) body = NON_CONSTANT_CONST.matcher(body).replaceAll("$1");
            body = body.replace("gl_Fog.color", "vec4(amethystF_fogColor, 1.0)").replace("gl_Fog.start", "amethystF_fogStart")
                .replace("gl_Fog.end", "amethystF_fogEnd").replace("gl_Fog.density", "amethystF_fogDensity")
                .replace("gl_Fog.scale", "(1.0 / max(amethystF_fogEnd - amethystF_fogStart, 0.001))");
            String view = viewMatrix();
            String projection = projectionMatrix();
            body = replaceRequired(body, "gl_ModelViewProjectionMatrix", "\\bgl_ModelViewProjectionMatrix\\b", "(" + projection + " * " + view + ")");
            body = replaceRequired(body, "gl_ModelViewMatrixInverse", "\\bgl_ModelViewMatrixInverse\\b", view + "Inverse");
            body = replaceRequired(body, "gl_ModelViewMatrix", "\\bgl_ModelViewMatrix\\b", view);
            body = replaceRequired(body, "gl_ProjectionMatrixInverse", "\\bgl_ProjectionMatrixInverse\\b", projection + "Inverse");
            body = replaceRequired(body, "gl_ProjectionMatrix", "\\bgl_ProjectionMatrix\\b", projection);
            body = replaceRequired(body, "gl_NormalMatrix", "\\bgl_NormalMatrix\\b", "mat3(" + view + ")");
            body = replaceRequired(body, "gl_TextureMatrix", "gl_TextureMatrix\\s*\\[\\s*1\\s*\\]", LIGHTMAP_MATRIX);
            body = replaceRequired(body, "gl_TextureMatrix", "gl_TextureMatrix\\s*\\[\\s*\\d\\s*\\]", "mat4(1.0)");
            body = EMIT_VERTEX.matcher(body).replaceAll("amethystEmit()");
            String mainCall = MAIN.matcher(body).find() ? "    amethystPackMain();\n" : "";
            body = MAIN.matcher(body).replaceFirst("void amethystPackMain()");
            boolean packDepth = mode.world() && !mode.shadow();
            boolean exact = mode.gameVertices() && !mode.shadow();
            out.append("#define AMETHYST_PACK_PROJECTION ").append(projection).append('\n');
            out.append("#define AMETHYST_PACK_PROJECTION_INVERSE ").append(projection).append("Inverse\n");
            if (packDepth) {
                out.append("layout(location = 30) out vec2 amethystPackDepth;\n");
            }
            if (exact) {
                out.append("layout(location = 40) in vec4 amethystGsExact[];\nlayout(location = 41) in vec4 amethystGsExpected[];\n");
            }
            out.append("//@@AMETHYST_FORWARD_DECLARATIONS@@\n");
            out.append("int amethystEmitIndex = 0;\nvoid amethystEmit() {\n");
            out.append("    float amethystBest = 3.4e38;\n");
            out.append("    for (int amethystK = 0; amethystK < gl_in.length(); amethystK++) {\n");
            out.append("        float amethystD = distance(gl_Position, ").append(exact ? "amethystGsExpected[amethystK]"
                : "gl_in[amethystK].gl_Position").append(");\n");
            out.append("        if (amethystD < amethystBest) {\n            amethystBest = amethystD;\n"
                + "            amethystEmitIndex = amethystK;\n        }\n    }\n");
            if (packDepth) {
                out.append("    amethystPackDepth = gl_Position.zw;\n");
            }
            if (mode.shadow()) {
                out.append("    gl_Position.z = (gl_Position.z + gl_Position.w) * 0.5;\n");
            }
            if (exact) {
                out.append("    vec4 amethystExact = amethystGsExact[amethystEmitIndex];\n")
                    .append("    vec4 amethystExpected = amethystGsExpected[amethystEmitIndex];\n").append(PLACE_EXACTLY);
            }
            if (mode == Mode.CELESTIAL) {
                out.append("    gl_Position.z = 0.0;\n");
            }
            out.append("//@@AMETHYST_FORWARD@@\n    EmitVertex();\n}\n");
            for (var line : setup) {
                out.append(line).append('\n');
            }
            body = RESERVED.matcher(body).replaceAll("amethystWord_$1");
            out.append(dropDuplicateFunctions(body)).append('\n');
            return out.append("void main() {\n").append(mainCall).append("}\n").toString();
        }

        String finish(Map<String, Integer> slots, boolean frontColor) {
            var out = new StringBuilder();
            // A pack may use a frame value's name for its own variable, so only declared names are mapped.
            for (var name : frameNames) {
                out.append("#define ").append(name).append(" amethystF_").append(name).append('\n');
            }
            for (var name : customNames) {
                out.append("#define ").append(name).append(" amethystC_").append(name).append('\n');
            }
            for (var global : globals) {
                out.append(global).append('\n');
            }
            String body = zeroInitialized(source);
            var inputsMatcher = Pattern.compile("@@IN ([^|]*)\\|(\\w+)\\|(\\w+)\\|([^@]*)@@").matcher(body);
            body = inputsMatcher.replaceAll(match -> Matcher.quoteReplacement(structs.containsKey(match.group(2))
                && match.group(4).isEmpty() ? flatten(match.group(1), match.group(2), match.group(3), true, slots)
                : "layout(location = " + slots.get(match.group(3)) + ") " + match.group(1) + "in " + match.group(2)
                    + " " + (match.group(3).equals(lodColor)
                        ? "amethystLodInput;\n" + match.group(2) + " " + lodColor : match.group(3)) + match.group(4) + ";"));
            var outputsMatcher = Pattern.compile("@@OUT_V ([^|]*)\\|(\\w+)\\|(\\w+)\\|([^@]*)@@").matcher(body);
            body = outputsMatcher.replaceAll(match -> {
                if (structs.containsKey(match.group(2)) && match.group(4).isEmpty()) {
                    return Matcher.quoteReplacement(flatten(match.group(1), match.group(2), match.group(3), false, slots));
                }
                Integer slot = slots.get(match.group(3));
                return Matcher.quoteReplacement("layout(location = " + slot + ") " + match.group(1) + "out "
                    + match.group(2) + " " + match.group(3) + match.group(4) + ";");
            });
            // Frame values and custom uniforms are real uniforms in OpenGL, so a pack may #define their names to
            // something else (photon does in the End); our macro of the same name steps aside first.
            var mapped = new TreeSet<String>(frameNames);
            mapped.addAll(customNames);
            if (!mapped.isEmpty() && body.contains("define")) {
                body = REDEFINE.matcher(body).replaceAll(match -> mapped.contains(match.group(2))
                    ? Matcher.quoteReplacement(match.group(1) + "#undef " + match.group(2) + "\n" + match.group(0))
                    : Matcher.quoteReplacement(match.group(0)));
            }
            // OpenGL drivers accept these in constant initializers; the GLSL rules and Vulkan do not.
            if (body.contains("const")) body = NON_CONSTANT_CONST.matcher(body).replaceAll("$1");
            if (!fragment && mode.gameVertices()) {
                // The game's vertex inputs take these names; a pack's own variables of the same name step aside.
                body = VANILLA_INPUTS.matcher(body).replaceAll("amethystP_$1");
            }
            body = body.replace("gl_Fog.color", "vec4(amethystF_fogColor, 1.0)").replace("gl_Fog.start", "amethystF_fogStart")
                .replace("gl_Fog.end", "amethystF_fogEnd").replace("gl_Fog.density", "amethystF_fogDensity")
                .replace("gl_Fog.scale", "(1.0 / max(amethystF_fogEnd - amethystF_fogStart, 0.001))");
            var texCoords = new TreeSet<Integer>();
            var texMatcher = TEX_COORD.matcher(body);
            while (texMatcher.find()) {
                texCoords.add(Integer.parseInt(texMatcher.group(1)));
            }
            body = TEX_COORD.matcher(body).replaceAll("amethystTexCoord$1");
            for (int index : texCoords) {
                out.append("layout(location = ").append(24 + index).append(") ").append(fragment ? "in" : "out")
                    .append(" vec4 amethystTexCoord").append(index).append(";\n");
            }
            if (body.contains("gl_FogFragCoord")) {
                body = body.replace("gl_FogFragCoord", "amethystFogFragCoord");
                out.append("layout(location = 23) ").append(fragment ? "in" : "out").append(" float amethystFogFragCoord;\n");
            }
            String mainCall = MAIN.matcher(body).find() ? "    amethystPackMain();\n" : "";
            body = MAIN.matcher(body).replaceFirst("void amethystPackMain()");
            // What a world program leaves unwritten in its outputs, such as the color of a target it only sets
            // the alpha of, is zero; in SPIR-V it would be left over from other work, and show as stray light.
            var zeroed = new ArrayList<String>();
            String discard = "";
            if (fragment) {
                for (int i = 0; i < fragmentOutputs.size(); i++) {
                    var output = fragmentOutputs.get(i);
                    var explicit = Pattern.compile("location\\s*=\\s*(\\d+)").matcher(output[2]);
                    int location = explicit.find() ? Integer.parseInt(explicit.group(1)) : i;
                    body = body.replace("@@OUT" + i + "@@", "layout(location = " + location + ") out " + output[0]
                        + " " + output[1] + ";");
                    if (!output[1].contains("[")) {
                        zeroed.add(output[1] + " = " + output[0] + "(0);");
                    }
                }
                var used = new TreeSet<Integer>();
                var frag = FRAG_DATA.matcher(body);
                while (frag.find()) {
                    used.add(Integer.parseInt(frag.group(1)));
                }
                body = FRAG_DATA.matcher(body).replaceAll("amethystFragData$1");
                if (body.contains("gl_FragColor")) {
                    used.add(0);
                    body = body.replace("gl_FragColor", "amethystFragData0");
                }
                for (int index : used) {
                    out.append("layout(location = ").append(index).append(") out vec4 amethystFragData")
                        .append(index).append(";\n");
                    zeroed.add("amethystFragData" + index + " = vec4(0.0);");
                }
                // Only legacy gl_FragColor / gl_FragData[0] receive the fixed-function alpha test.
                // A named fragment output may store packed light in .a, not coverage.
                if (used.contains(0)) {
                    discard = "amethystFragData0";
                }
                if (frontColor && mode.world()) {
                    out.append("layout(location = 31) in vec4 amethystFrontColor;\n");
                    body = replaceRequired(body, "gl_Color", "\\bgl_Color\\b", "amethystFrontColor");
                } else {
                    body = replaceRequired(body, "gl_Color", "\\bgl_Color\\b", "vec4(1.0)");
                }
            } else if (mode == Mode.SKY) {
                out.append("""
                    vec2 amethystSkyNdc() {
                        return vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2)) * 2.0 - 1.0;
                    }
                    // The point on the far plane behind this pixel, relative to the camera.
                    vec3 amethystModelOf() {
                        vec4 view = amethystF_gbufferProjectionInverse * vec4(amethystSkyNdc(), 1.0, 1.0);
                        return mat3(amethystF_gbufferModelViewInverse) * (view.xyz / view.w);
                    }
                    #define amethystModel amethystModelOf()
                    #define amethystNormal vec3(0.0, 1.0, 0.0)
                    #define amethystTangent vec4(1.0, 0.0, 0.0, 1.0)
                    #define amethystColor vec4(amethystF_skyColor, 1.0)
                    #define UV0 (amethystSkyNdc() * 0.5 + 0.5)
                    #define UV2 ivec2(0, 240)
                    float amethystBlockId() {
                        return -1.0;
                    }
                    """);
            }
            if (!fragment && mode == Mode.WATER) {
                out.append("#define AMETHYST_WATER_PASS\n");
            }
            if (!fragment && mode.world()) {
                // The projection the pack's own vertex math uses, for matching its positions to the game's.
                out.append("#define AMETHYST_PACK_PROJECTION ").append(projectionMatrix()).append('\n');
                out.append("#define AMETHYST_PACK_PROJECTION_INVERSE ").append(projectionMatrix()).append("Inverse\n");
            }
            if (!fragment && mode.dh()) {
                out.append("#define AMETHYST_DH\n");
            }
            if (!fragment && mode.distant()) {
                out.append("#define AMETHYST_DISTANT\n");
            }
            if (!fragment && (mode == Mode.LOD_WATER || mode == Mode.DH_WATER)) {
                out.append("#define AMETHYST_DISTANT_CLEAR\n");
            }
            if (!fragment && mode.distant()) {
                // One face per instance. Nearby textured faces also pass unwrapped UVs to the fragment stage.
                out.append(HorizonPipeline.PACK_POSITION).append("""
                    vec3 amethystModelOf() {
                        return (amethystF_gbufferModelViewInverse * (amethystEntityModelViewMat
                            * vec4(amethystLodPosition(), 1.0))).xyz;
                    }
                    vec3 amethystNormalOf() {
                        #ifdef AMETHYST_DISTANT_CLEAR
                        // Distant water's side faces are steps between detail levels and units, not real walls of
                        // water; shading them like the surface keeps them from showing as dark lines.
                        if (((Quad.y >> 24) & 1u) != 0u) {
                            return vec3(0.0, 1.0, 0.0);
                        }
                        #endif
                        return amethystLodNormals[amethystLodFace()];
                    }
                    vec4 amethystTangentOf() {
                        vec3 normal = amethystNormalOf();
                        vec3 side = abs(normal.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
                        return vec4(normalize(cross(side, normal)), 1.0);
                    }
                    vec4 amethystLodColor() {
                        uint c = Quad.w;
                        vec3 color = vec3(float((c >> 16) & 255u), float((c >> 8) & 255u), float(c & 255u)) / 255.0;
                        bool tinted = ((Quad.y >> 24) & 1u) != 0u || (Quad.x >> 31) != 0u;
                        return vec4(tinted ? color : vec3(1.0), 1.0);
                    }
                    int amethystDhMaterial() {
                        int explicitMaterial = int((Quad.y >> 26) & 15u);
                        if (explicitMaterial != 0) return explicitMaterial;
                        bool tinted = ((Quad.y >> 24) & 1u) != 0u || (Quad.x >> 31) != 0u;
                        bool cutout = ((Quad.x >> 30) & 1u) != 0u;
                        uint blockLight = (Quad.y >> 20) & 15u;
                        #ifdef AMETHYST_DISTANT_CLEAR
                        return tinted ? DH_BLOCK_WATER : DH_BLOCK_UNKNOWN;
                        #else
                        if ((Quad.y & (1u << 25)) != 0u) return DH_BLOCK_WOOD;
                        if (tinted && cutout) return DH_BLOCK_LEAVES;
                        if (tinted) return DH_BLOCK_GRASS;
                        if (blockLight >= 14u) return DH_BLOCK_ILLUMINATED;
                        return DH_BLOCK_STONE;
                        #endif
                    }
                    #define dhMaterialId amethystDhMaterial()
                    // Tile mip RGB is straight color (LodModels.shrink); alpha is coverage/opacity, not a color scale.
                    #ifdef AMETHYST_DH
                    vec4 amethystDhColor() {
                        #if defined(AMETHYST_FAR) && !defined(AMETHYST_DISTANT_CLEAR)
                        return amethystLodColor();
                        #endif
                        vec2 tile = vec2(float(Quad.z % 128u), float((Quad.z & 16383u) / 128u)) * (16.0 / 2048.0) + 8.0 / 2048.0;
                        vec4 average = textureLod(amethystDistantAtlas, tile, 4.0);
                        vec3 color = average.rgb;
                        #ifdef AMETHYST_DISTANT_CLEAR
                        #ifdef AMETHYST_WATER_TINT
                        if (((Quad.y >> 26) & 15u) == uint(DH_BLOCK_WATER)) color = vec3(1.0);
                        #endif
                        // Distant Horizons passes a see-through block's average opacity; packs draw water by it.
                        return vec4(min(color, vec3(1.0)) * amethystLodColor().rgb, average.a);
                        #endif
                        return vec4(min(color, vec3(1.0)) * amethystLodColor().rgb, 1.0);
                    }
                    #endif
                    float amethystBlockId() {
                        #ifdef AMETHYST_DISTANT_WATER_ID
                        // Fully tinted see-through faces are water; packs find water by its block number.
                        if (((Quad.y >> 24) & 1u) != 0u) {
                            return float(AMETHYST_DISTANT_WATER_ID);
                        }
                        #endif
                        return -1.0;
                    }
                    #define UV0 (vec2(float(Quad.z % 128u), float((Quad.z & 16383u) / 128u)) * (16.0 / 2048.0) + 8.0 / 2048.0)
                    #define UV2 ivec2(int((Quad.y >> 20) & 15u) * 16, int((Quad.y >> 16) & 15u) * 16)
                    #define UV1 ivec2(0, 10)
                    #define amethystModel amethystModelOf()
                    #define amethystNormal amethystNormalOf()
                    #define amethystTangent amethystTangentOf()
                    #ifdef AMETHYST_DH
                    #define amethystColor amethystDhColor()
                    #else
                    #define amethystColor amethystLodColor()
                    #endif
                    #define amethystExactClip (amethystProjMat * (amethystEntityModelViewMat * vec4(amethystLodPosition(), 1.0)))
                    """);
            } else if (!fragment && mode.entityVertices() && mode.layout() == Mode.Layout.PARTICLE) {
                // Rain, snow and particles come in the game's particle layout: no normal and no overlay.
                out.append("""
                    layout(location = 0) in vec3 Position;
                    layout(location = 1) in vec2 UV0;
                    layout(location = 2) in vec4 Color;
                    layout(location = 3) in ivec2 UV2;
                    #define UV1 ivec2(0, 10)
                    #define Normal vec3(0.0, 1.0, 0.0)
                    """);
            } else if (!fragment && mode.entityVertices() && mode.layout() == Mode.Layout.COLOR_UV_LIGHT) {
                out.append("""
                    layout(location = 0) in vec3 Position;
                    layout(location = 1) in vec4 Color;
                    layout(location = 2) in vec2 UV0;
                    layout(location = 3) in ivec2 UV2;
                    #define UV1 ivec2(0, 10)
                    #define Normal vec3(0.0, 1.0, 0.0)
                    """);
            } else if (!fragment && mode.entityVertices() && mode.layout() == Mode.Layout.LINE) {
                // The game's lines: each end twice, with the direction to the other end as its normal.
                out.append("""
                    layout(location = 0) in vec3 Position;
                    layout(location = 1) in vec4 Color;
                    layout(location = 2) in vec3 Normal;
                    layout(location = 3) in float LineWidth;
                    // The game draws lines a little toward the camera, so they show over the faces they outline.
                    #define AMETHYST_LINE_SCALE mat4(255.0 / 256.0, 0.0, 0.0, 0.0, 0.0, 255.0 / 256.0, 0.0, 0.0, 0.0, 0.0, 255.0 / 256.0, 0.0, 0.0, 0.0, 0.0, 1.0)
                    #define UV0 vec2(0.0)
                    #define UV1 ivec2(0, 10)
                    #define UV2 ivec2(240, 240)
                    """);
            } else if (!fragment && mode.entityVertices() && mode.layout() == Mode.Layout.CLOUD) {
                // The game's clouds have no vertices: each face is three numbers in the cloud face buffer, unpacked
                // the way the game's cloud shader does, four vertices to a face.
                out.append("""
                    layout(std140) uniform CloudInfo {
                        vec4 amethystCloudColor;
                        vec3 amethystCloudOffset;
                        vec3 amethystCellSize;
                    };
                    uniform isamplerBuffer CloudFaces;
                    const vec3 amethystCloudNormals[6] = vec3[6](vec3(0, -1, 0), vec3(0, 1, 0), vec3(0, 0, -1),
                        vec3(0, 0, 1), vec3(-1, 0, 0), vec3(1, 0, 0));
                    const float amethystCloudShades[6] = float[6](0.7, 1.0, 0.8, 0.8, 0.9, 0.9);
                    int amethystCloudFlags() {
                        return texelFetch(CloudFaces, (gl_VertexIndex / 4) * 3 + 2).r;
                    }
                    vec3 amethystCloudPosition() {
                        int index = (gl_VertexIndex / 4) * 3;
                        int flags = amethystCloudFlags();
                        int cellX = (texelFetch(CloudFaces, index).r << 1) | ((flags & 128) >> 7);
                        int cellZ = (texelFetch(CloudFaces, index + 1).r << 1) | ((flags & 64) >> 6);
                        int corner = gl_VertexIndex % 4;
                        int vertex = (flags & 7) * 4 + ((flags & 16) != 0 ? 3 - corner : corner);
                        vec3 local = vec3(float((0xF03CC3 >> vertex) & 1), float((0x6666F0 >> vertex) & 1),
                            float((0xC3F066 >> vertex) & 1));
                        return (local + vec3(cellX, 0, cellZ)) * amethystCellSize + amethystCloudOffset;
                    }
                    vec3 amethystCloudNormal() {
                        int flags = amethystCloudFlags();
                        return amethystCloudNormals[flags & 7] * ((flags & 16) != 0 ? -1.0 : 1.0);
                    }
                    vec4 amethystCloudColorOf() {
                        int flags = amethystCloudFlags();
                        float shade = (flags & 32) != 0 ? 1.0 : amethystCloudShades[flags & 7];
                        return vec4(vec3(shade), 1.0) * amethystCloudColor;
                    }
                    #define Position amethystCloudPosition()
                    #define Color amethystCloudColorOf()
                    #define Normal amethystCloudNormal()
                    #define UV0 vec2(0.5)
                    #define UV1 ivec2(0, 10)
                    #define UV2 ivec2(240, 240)
                    """);
            } else if (!fragment && mode.entityVertices() && mode.layout() == Mode.Layout.UV) {
                // The sun, the moon and the glint: a position and a texture coordinate only.
                out.append("""
                    layout(location = 0) in vec3 Position;
                    layout(location = 1) in vec2 UV0;
                    #define UV1 ivec2(0, 10)
                    #define UV2 ivec2(240, 240)
                    #define Normal vec3(0.0, 0.0, 1.0)
                    """).append(mode.glint() ? GLINT_COLOR : "#define Color vec4(1.0)\n");
            } else if (!fragment && mode.entityVertices()) {
                out.append("""
                    layout(location = 0) in vec3 Position;
                    layout(location = 1) in vec4 Color;
                    layout(location = 2) in vec2 UV0;
                    layout(location = 3) in ivec2 UV1;
                    layout(location = 4) in ivec2 UV2;
                    layout(location = 5) in vec3 Normal;
                    """);
                if (mode == Mode.GLINT_SHARED) {
                    // The glint has neither the color nor the light of what it lies on.
                    out.append(GLINT_COLOR).append("#define UV1 ivec2(0, 10)\n#define UV2 ivec2(240, 240)\n");
                }
            }
            if (!fragment && mode.entityVertices()) {
                out.append("""
                    #ifndef AMETHYST_LINE_SCALE
                    #define AMETHYST_LINE_SCALE mat4(1.0)
                    #endif
                    // Entity vertices are placed by their own model-view matrix; packs want them relative to the camera.
                    vec3 amethystModelOf() {
                        return (amethystF_gbufferModelViewInverse * (amethystEntityModelViewMat * vec4(Position, 1.0))).xyz;
                    }
                    vec3 amethystNormalOf() {
                        return normalize(mat3(amethystF_gbufferModelViewInverse) * (mat3(amethystEntityModelViewMat) * Normal));
                    }
                    vec4 amethystTangentOf() {
                        vec3 normal = amethystNormalOf();
                        vec3 side = abs(normal.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
                        return vec4(normalize(cross(side, normal)), 1.0);
                    }
                    vec2 amethystUv0() {
                        return amethystDrawFlags.x == 1 ? UV0 : (amethystTextureMat * vec4(UV0, 0.0, 1.0)).xy;
                    }
                    float amethystBlockId() {
                        return -1.0;
                    }
                    #define amethystModel amethystModelOf()
                    #define amethystNormal amethystNormalOf()
                    #define amethystTangent amethystTangentOf()
                    #define amethystColor (Color * amethystColorModulator)
                    #define amethystExactClip (amethystProjMat * (AMETHYST_LINE_SCALE * (amethystEntityModelViewMat * vec4(Position, 1.0))))
                    """);
            }
            if (!fragment && mode.terrainVertices()) {
                out.append("#define amethystExactClip (amethystProjMat * amethystModelViewMat * vec4(amethystModel, 1.0))\n");
                out.append(TerrainVertices.INPUT);
                out.append("""
                    vec3 amethystModelOf() {
                        return Position + vec3(ChunkPosition - amethystCameraBlockPos) + amethystCameraOffset;
                    }
                    // Amethyst marks each block face's direction in the vertex alpha when it builds the mesh.
                    int amethystFace() {
                        int face = int(Color.a * 255.0 + 0.5) - 248;
                        return face >= 0 && face < 6 ? face : 6;
                    }
                    // Quads facing no axis, such as plants' crossed planes, carry one of eight compass directions
                    // in alpha 232-239, or 240-247 when tilted upwards.
                    int amethystSlant() {
                        int code = int(Color.a * 255.0 + 0.5) - 232;
                        return code >= 0 && code < 16 ? code : -1;
                    }
                    vec3 amethystNormalOf() {
                        const vec3 normals[7] = vec3[7](vec3(1.0, 0.0, 0.0), vec3(-1.0, 0.0, 0.0), vec3(0.0, 1.0, 0.0),
                            vec3(0.0, -1.0, 0.0), vec3(0.0, 0.0, 1.0), vec3(0.0, 0.0, -1.0), vec3(0.0, 1.0, 0.0));
                        int slant = amethystSlant();
                        if (slant >= 0) {
                            float angle = float(slant & 7) * 0.78539816;
                            vec3 level = vec3(cos(angle), 0.0, sin(angle));
                            return slant >= 8 ? normalize(level + vec3(0.0, 1.0, 0.0)) : level;
                        }
                        return normals[amethystFace()];
                    }
                    vec4 amethystTangentOf() {
                        const vec3 tangents[7] = vec3[7](vec3(0.0, 0.0, -1.0), vec3(0.0, 0.0, 1.0), vec3(1.0, 0.0, 0.0),
                            vec3(1.0, 0.0, 0.0), vec3(1.0, 0.0, 0.0), vec3(-1.0, 0.0, 0.0), vec3(1.0, 0.0, 0.0));
                        int slant = amethystSlant();
                        if (slant >= 0) {
                            float angle = float(slant & 7) * 0.78539816;
                            return vec4(normalize(cross(vec3(0.0, 1.0, 0.0), vec3(cos(angle), 0.0, sin(angle)))), 1.0);
                        }
                        return vec4(tangents[amethystFace()], 1.0);
                    }
                    // Amethyst marks the corner of its texture area each vertex is at in the lowest bit of each
                    // texture coordinate: 1 on the right or bottom edge.
                    vec2 amethystSpriteCorner() {
                        return vec2(floatBitsToUint(UV0) & uvec2(1u));
                    }
                    // Iris gives the middle of the quad's texture area; this is the middle of a 16-texel sprite.
                    vec2 amethystMidUv() {
                        return UV0 + (1.0 - 2.0 * amethystSpriteCorner()) * 8.0 / vec2(textureSize(amethystBlockIds, 0));
                    }
                    // The block number from the pack's block.properties, looked up by where the sprite is in the atlas.
                    // A vertex lies on its sprite's edge, so the lookup steps half a texel inwards, or a face could
                    // read the number of the sprite next to it.
                    float amethystBlockId() {
                        vec2 texel = floor(UV0 * vec2(textureSize(amethystBlockIds, 0)) + 0.5 - amethystSpriteCorner());
                        vec4 id = texelFetch(amethystBlockIds, ivec2(texel), 0);
                        return id.b > 0.5 ? floor(id.r * 255.0 + 0.5) + floor(id.g * 255.0 + 0.5) * 256.0 : -1.0;
                    }
                    vec4 amethystColorOf() {
                        #ifdef AMETHYST_WATER_PASS
                        // The direction mark is not part of the color: translucent terrain's vertices are opaque.
                        return vec4(Color.rgb, amethystFace() < 6 ? 1.0 : Color.a);
                        #endif
                        // Minecraft darkens block sides by direction; packs light faces themselves.
                        const float shades[7] = float[7](0.6, 0.6, 1.0, 0.5, 0.8, 0.8, 1.0);
                        float shade = shades[amethystFace()];
                        #ifdef AMETHYST_AO_LEVEL
                        // The pack changes the game's corner shading, or wants it in the alpha instead of the color.
                        float brightness = amethystBrightness();
                        if (brightness > 0.0 && brightness < 1.0) {
                            float corner = mix(1.0, min(brightness / shade, 1.0), AMETHYST_AO_LEVEL);
                            vec3 tint = min(Color.rgb / brightness, vec3(1.0));
                            #ifdef AMETHYST_SEPARATE_AO
                            return vec4(tint, corner);
                            #else
                            return vec4(tint * corner, 1.0);
                            #endif
                        }
                        #endif
                        return vec4(min(Color.rgb / shade, vec3(1.0)), 1.0);
                    }
                    #define amethystModel amethystModelOf()
                    #define amethystNormal amethystNormalOf()
                    #define amethystTangent amethystTangentOf()
                    #define amethystColor amethystColorOf()
                    """);
            }
            if (!fragment && mode.world()) {
                if (body.contains("gl_FrontColor")) {
                    out.append("layout(location = 31) out vec4 amethystFrontColor;\n");
                    body = body.replace("gl_FrontColor", "amethystFrontColor");
                }
                boolean dh = mode.dh();
                String vertex = "vec4(amethystModel, 1.0)";
                String view = viewMatrix();
                String projection = projectionMatrix();
                body = body.replace("ftransform()", "(" + projection + " * (" + view + " * " + vertex + "))");
                body = replaceRequired(body, "gl_ModelViewProjectionMatrix", "\\bgl_ModelViewProjectionMatrix\\b", "(" + projection + " * " + view + ")");
                body = replaceRequired(body, "gl_ModelViewMatrixInverse", "\\bgl_ModelViewMatrixInverse\\b", view + "Inverse");
                body = replaceRequired(body, "gl_ModelViewMatrix", "\\bgl_ModelViewMatrix\\b", view);
                body = replaceRequired(body, "gl_ProjectionMatrixInverse", "\\bgl_ProjectionMatrixInverse\\b", projection + "Inverse");
                body = replaceRequired(body, "gl_ProjectionMatrix", "\\bgl_ProjectionMatrix\\b", projection);
                body = replaceRequired(body, "gl_NormalMatrix", "\\bgl_NormalMatrix\\b", "mat3(" + view + ")");
                    // Distant Horizons gives dh programs light already scaled to 0..1, as (level + 0.5) / 16, with
                    // no lightmap matrix: Bliss reads it raw, Complementary through the matrix.
                body = replaceRequired(body, "gl_TextureMatrix", "gl_TextureMatrix\\s*\\[\\s*1\\s*\\]", dh ? "mat4(1.0)" : LIGHTMAP_MATRIX);
                body = replaceRequired(body, "gl_TextureMatrix", "gl_TextureMatrix\\s*\\[\\s*\\d\\s*\\]", "mat4(1.0)");
                body = replaceRequired(body, "gl_MultiTexCoord0", "\\bgl_MultiTexCoord0\\b", "vec4(" + uv() + ", 0.0, 1.0)");
                body = replaceRequired(body, "gl_MultiTexCoord", "\\bgl_MultiTexCoord[12]\\b", dh ? "vec4((vec2(UV2) + 8.0) / 256.0, 0.0, 1.0)"
                        : "vec4(vec2(UV2), 0.0, 1.0)");
                body = replaceRequired(body, "gl_MultiTexCoord", "\\bgl_MultiTexCoord\\d\\b", "vec4(0.0, 0.0, 0.0, 1.0)");
                body = replaceRequired(body, "gl_Vertex", "\\bgl_Vertex\\b", vertex);
                body = replaceRequired(body, "gl_Normal", "\\bgl_Normal\\b", "amethystNormal");
                body = replaceRequired(body, "gl_Color", "\\bgl_Color\\b", "amethystColor");
            } else if (!fragment) {
                if (body.contains("gl_FrontColor")) {
                    out.append("layout(location = 31) out vec4 amethystFrontColor;\n");
                    body = body.replace("gl_FrontColor", "amethystFrontColor");
                }
                String uv = FULLSCREEN_UV;
                // Packs that place their own quad from the vertex number see Iris's numbers.
                out.append("#undef gl_VertexID\n#define gl_VertexID ").append(FULLSCREEN_INDEX).append('\n');
                body = body.replace("ftransform()", "(amethystOrtho * " + uv + ")");
                body = replaceRequired(body, "gl_ModelViewProjectionMatrix", "\\bgl_ModelViewProjectionMatrix\\b", "amethystOrtho");
                body = replaceRequired(body, "gl_ProjectionMatrix", "\\bgl_ProjectionMatrix\\b", "amethystOrtho");
                body = replaceRequired(body, "gl_ModelViewMatrix", "\\bgl_ModelViewMatrix\\b", "mat4(1.0)");
                body = replaceRequired(body, "gl_TextureMatrix", "gl_TextureMatrix\\s*\\[\\s*\\d\\s*\\]", "mat4(1.0)");
                body = replaceRequired(body, "gl_MultiTexCoord", "\\bgl_MultiTexCoord\\d\\b", uv);
                body = replaceRequired(body, "gl_Vertex", "\\bgl_Vertex\\b", uv);
                body = replaceRequired(body, "gl_Normal", "\\bgl_Normal\\b", "vec3(0.0, 0.0, 1.0)");
                body = replaceRequired(body, "gl_NormalMatrix", "\\bgl_NormalMatrix\\b", "mat3(1.0)");
                body = replaceRequired(body, "gl_Color", "\\bgl_Color\\b", "vec4(1.0)");
            }
            boolean packDepth = mode.world() && !mode.shadow();
            if (!fragment && geometryFollows && mode.gameVertices() && !mode.shadow()) {
                out.append("layout(location = 40) out vec4 amethystGsExact;\nlayout(location = 41) out vec4 amethystGsExpected;\n");
            }
            if (packDepth && !fragment) {
                out.append("layout(location = 30) out vec2 amethystPackDepth;\n");
            } else if (packDepth) {
                // Packs read OpenGL window depth from gl_FragCoord.z; the game's is reversed, Vulkan style.
                out.append("layout(location = 30) in vec2 amethystPackDepth;\n");
                if (mode.entityVertices()) {
                    // As in Iris, the hand's window depth is squeezed toward the middle by MC_HAND_DEPTH. Packs rely
                    // on it: Complementary finds the hand's position at gl_FragCoord.z + 0.38, which with the plain
                    // depth lands beyond the far plane and lights the hand pure white in sunlight.
                    out.append("float amethystWindowDepth() {\n"
                        + "    float ndc = amethystPackDepth.x / amethystPackDepth.y;\n"
                        + "    if (amethystDrawIds.w == " + EntityDraws.STAGE_HAND_SOLID + " || amethystDrawIds.w == "
                        + EntityDraws.STAGE_HAND_TRANSLUCENT + ") ndc *= 0.125;\n"
                        + "    return ndc * 0.5 + 0.5;\n}\n");
                    out.append("#define amethystFragCoord vec4(gl_FragCoord.xy, amethystWindowDepth(), gl_FragCoord.w)\n");
                } else {
                    out.append("#define amethystFragCoord vec4(gl_FragCoord.xy, "
                        + "amethystPackDepth.x / amethystPackDepth.y * 0.5 + 0.5, gl_FragCoord.w)\n");
                }
                body = replaceRequired(body, "gl_FragCoord", "\\bgl_FragCoord\\b", "amethystFragCoord");
            }
            if (cutout) out.append(fragment ? LodTexture.FACE : LodTexture.VERTEX);
            if (fragment && lodColor != null) out.append(LodTexture.FRAGMENT).append(LodTexture.DH);
            if (fragment && lodTexture) out.append(LodTexture.FRAGMENT).append(LodTexture.TERRAIN);
            if (overlay && (fragment || geometry)) {
                out.append(geometry || geometryFollows ? "#define amethystEntityColor vec4(0.0)\n"
                    : "layout(location = 45) flat in vec4 amethystEntityColor;\n");
            } else if (overlay) {
                // What the game's overlay texture holds at these coordinates, with alpha as how much of it shows, as in Iris.
                out.append("""
                    vec4 amethystEntityColor = UV1.y < 8 ? vec4(1.0, 0.0, 0.0, 77.0 / 255.0) : vec4(vec3(1.0), float(UV1.x) * 0.05);
                    """);
                if (!geometryFollows) out.append("layout(location = 45) flat out vec4 amethystEntityColorOut;\n");
            }
            for (var line : setup) {
                out.append(line).append('\n');
            }
            // Words GLSL keeps for later use, which older compilers let packs use as names.
            body = RESERVED.matcher(body).replaceAll("amethystWord_$1");
            if (fragment && mode.distant()) {
                // How far a pixel is by the measure the render distance goes by, across the ground or straight up. Depth
                // along the view is less toward the sides of the screen, where far water then counted as near.
                out.append("""
                    vec3 amethystPlace() {
                        vec2 ndc = gl_FragCoord.xy / vec2(amethystF_viewWidth, amethystF_viewHeight) * 2.0 - 1.0;
                        vec3 ray = (amethystF_gbufferProjectionInverse * vec4(ndc, 1.0, 1.0)).xyz;
                        return mat3(amethystF_gbufferModelViewInverse) * (ray / (-ray.z * gl_FragCoord.w));
                    }
                    float amethystDistance() {
                        vec3 at = amethystPlace();
                        return max(length(at.xz), abs(at.y));
                    }
                    float amethystGround() {
                        return length(amethystPlace().xz);
                    }
                    """);
            }
            if (fragment && mode.dh()) {
                // Distant Horizons draws under the real terrain, so packs fade its terrain out well inside the
                // render distance. Amethyst leaves the chunks the game draws out of distant meshes: there, distant
                // terrain only stands in for chunks not drawn yet, and that fade left holes to the sky while flying.
                // A return right after the discard belongs to it: left behind, the program ended with nothing written and
                // the terrain was a flat dark shape.
                out.append("""
                    bool amethystDistantDiscards() {
                        return amethystDistance() >= amethystF_far;
                    }
                    """);
                body = DISCARD.matcher(body).replaceAll("{ if (amethystDistantDiscards()) { discard;$1 } }");
            }
            out.append(dropDuplicateFunctions(body)).append('\n');
            if (fragment && mode.distant()) out.append(HorizonPipeline.FADE);
            if (handsOver && cutout) {
                if (fragment) out.append(HorizonPipeline.HAND_OVER);
            } else if (handsOver) {
                out.append("layout(location = 43) ").append(fragment ? "in" : "out").append(" vec2 amethystCell;\n");
                if (fragment) out.append(HorizonPipeline.HAND_OVER);
            }
            out.append("void main() {\n");
            if (cutout) out.append(fragment ? "    amethystReadFace();\n" : "    amethystHandOnFace();\n");
            if (fragment && mode.distant()) {
                out.append("#ifdef AMETHYST_FAR\n    amethystFarFade(amethystTextureMat[0][2], amethystTextureMat[0][3], length(amethystPlace()));\n");
                // Only where there is water: the cells of the height field that reach the shore are cut off half way.
                if (handsOver && (mode == Mode.LOD_WATER || mode == Mode.DH_WATER)) {
                    out.append("    if (amethystCell.x < 0.5) discard;\n");
                }
                out.append("#else\n    amethystFade(amethystTextureMat[0][2], amethystTextureMat[0][3], length(amethystPlace()));\n");
                if (handsOver) out.append("    amethystHandOver(amethystTextureMat[")
                    .append(mode == Mode.LOD_WATER || mode == Mode.DH_WATER ? 2 : 3).append("], amethystCell);\n");
                out.append("#endif\n");
                // Distant water inside the render distance only stands in for chunks not drawn yet, and is drawn
                // with the pack's own water program there so it looks like the real water beside it; its distant
                // water program draws the rest. Where the two differ (Sildur's reflects more far away), one gives way
                // to the other bit by bit past the render distance instead of along a line across the sea.
                // Only across the ground, as chunks load: from high up all distant water counted as far away.
                String near = "amethystGround() / amethystF_far - 1.0 < "
                    + "float(AMETHYST_WATER_FADE) * fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))))";
                out.append("#ifdef AMETHYST_WATER_INSIDE\n    if (!(").append(near).append(")) discard;\n#endif\n");
                out.append("#ifdef AMETHYST_WATER_OUTSIDE\n    if (").append(near).append(") discard;\n#endif\n");
            }
            if (!fragment && overlay && !geometryFollows) out.append("    amethystEntityColorOut = amethystEntityColor;\n");
            if (fragment && cutout) out.append("    amethystCutout();\n");
            if (!fragment && handsOver && !cutout) {
                out.append("#ifdef AMETHYST_FAR\n    amethystCell = vec2(amethystWaterDepth != 0u ? 1.0 : 0.0, 0.0);\n#else\n")
                    .append("    amethystCell = amethystCellOf(Quad, (amethystLodPosition() - amethystModelOffset).xz);\n#endif\n");
            }
            if (fragment && lodColor != null) {
                out.append("    ").append(lodColor).append(" = amethystLodInput;\n    ").append(lodColor)
                    .append(".rgb *= amethystSurfaceDetail();\n");
            }
            if (fragment) {
                structCopies.forEach(line -> out.append(line).append('\n'));
                if (mode.world()) {
                    zeroed.forEach(line -> out.append("    ").append(line).append('\n'));
                }
            }
            out.append(mainCall);
            if (!fragment) {
                structCopies.forEach(line -> out.append(line).append('\n'));
            }
            if (!fragment && geometryFollows) {
                // The geometry program reads gl_Position as the pack wrote it, and places each vertex it emits.
                if (mode.gameVertices() && !mode.shadow()) {
                    out.append("    amethystGsExact = amethystExactClip;\n    amethystGsExpected = AMETHYST_PACK_PROJECTION"
                        + " * (amethystF_gbufferModelView * vec4(amethystModel, 1.0));\n");
                }
                if (packDepth) {
                    out.append("    amethystPackDepth = gl_Position.zw;\n");
                }
                return out.append("}\n").toString();
            }
            if (!fragment && mode.shadow()) {
                // OpenGL's depth runs from -1 to 1, Vulkan's from 0 to 1.
                out.append("    gl_Position.z = (gl_Position.z + gl_Position.w) * 0.5;\n");
            }
            if (!fragment && packDepth) {
                out.append("    amethystPackDepth = gl_Position.zw;\n");
            }
            if (!fragment && mode == Mode.SKY) {
                // At the far plane of the game's reversed depth, so only pixels the game left empty pass.
                out.append("    gl_Position = vec4(amethystSkyNdc(), 0.0, 1.0);\n");
            }
            if (!fragment && mode.gameVertices() && !mode.shadow()) {
                // Exactly the game's own position math where the pack left the vertex in place, so the depth matches
                // what the game drew; moved vertices, such as waving leaves or water, go from the pack's clip space
                // to the game's.
                out.append("    vec4 amethystExact = amethystExactClip;\n    vec4 amethystExpected = AMETHYST_PACK_PROJECTION"
                    + " * (amethystF_gbufferModelView * vec4(amethystModel, 1.0));\n")
                    // The glint lies on what is already drawn and only passes at its exact depth, so it cannot be shifted.
                    .append(mode.glint() ? PLACE_EXACTLY.replace("#ifdef AMETHYST_DISTANT", "#if 1") : PLACE_EXACTLY);
                if (mode == Mode.WATER) out.append(CALM_WATER);
            }
            if (!fragment && mode == Mode.LINE && !Pattern.compile("\\bgl_Vertex(ID|Index)\\b").matcher(body).find()) {
                // Widened on screen as the game's line shader does, around where the pack put the line's end;
                // packs that tell the two copies of each end apart widen lines themselves.
                out.append("""
                        vec4 amethystLineEnd = amethystProjMat * (AMETHYST_LINE_SCALE
                            * (amethystEntityModelViewMat * vec4(Position + Normal, 1.0)));
                        vec3 amethystNdc1 = gl_Position.xyz / gl_Position.w;
                        vec3 amethystNdc2 = amethystLineEnd.xyz / amethystLineEnd.w;
                        vec2 amethystScreen = vec2(amethystF_viewWidth, amethystF_viewHeight);
                        vec2 amethystLineDirection = normalize((amethystNdc2.xy - amethystNdc1.xy) * amethystScreen);
                        vec2 amethystLineOffset = vec2(-amethystLineDirection.y, amethystLineDirection.x) * LineWidth
                            / amethystScreen;
                        if (amethystLineOffset.x < 0.0) {
                            amethystLineOffset = -amethystLineOffset;
                        }
                        if (gl_VertexIndex % 2 != 0) {
                            amethystLineOffset = -amethystLineOffset;
                        }
                        gl_Position = vec4((amethystNdc1 + vec3(amethystLineOffset, 0.0)) * gl_Position.w, gl_Position.w);
                    """);
            }
            if (!fragment && mode == Mode.CELESTIAL) {
                // The sun and moon stay at the far plane of the game's reversed depth, behind all terrain.
                out.append("    gl_Position.z = 0.0;\n");
            }
            if (fragment && mode.world() && !discard.isEmpty()) {
                // alphaTest.<program> from shaders.properties sets AMETHYST_ALPHA_FAILS; without it, cut-out
                // programs drop nearly clear pixels as the game's own cut-out layers do.
                // See-through entities too: the game's entity_translucent cuts out at 0.1, and they write depth.
                boolean byDefault = mode == Mode.TERRAIN || mode.shadow() || mode == Mode.ENTITY
                    || mode == Mode.ENTITY_TRANSLUCENT || mode == Mode.BLOCK || mode == Mode.PARTICLES
                    || mode == Mode.DAMAGED;
                out.append(byDefault ? "#ifndef AMETHYST_ALPHA_FAILS\n#define AMETHYST_ALPHA_FAILS(a) ((a) < 0.1)\n#endif\n"
                    : "").append("#ifdef AMETHYST_ALPHA_FAILS\n    if (AMETHYST_ALPHA_FAILS(").append(discard)
                    .append(".a)) {\n        discard;\n    }\n#endif\n");
            }
            return out.append("}\n").toString();
        }
    }

    /** The glint's color, dimmed by the player's Glint Strength setting as in the game. */
    private static final String GLINT_COLOR = "#define Color vec4(vec3(amethystGlintAlpha), 1.0)\n";

    /**
     * Places a vertex the pack put at gl_Position, given amethystExact (the game's clip position of the vertex it
     * comes from) and amethystExpected (where the pack's projection puts that vertex unmoved): exactly the game's
     * where the pack left it in place, so the depth matches what the game drew; moved vertices, such as waving leaves
     * or water, go from the pack's clip space to the game's.
     */
    static final String PLACE_EXACTLY = """
            if (distance(gl_Position, amethystExpected) <= 1.0e-4 * max(abs(amethystExpected.w), 1.0)) {
                gl_Position = amethystExact;
            } else if (abs(gl_Position.w - amethystExpected.w) <= 1.0e-4 * max(abs(amethystExpected.w), 1.0)
                    && abs(gl_Position.z - amethystExpected.z) <= 1.0e-4 * max(abs(amethystExpected.w), 1.0)
                    && all(lessThan(abs(gl_Position.xy - amethystExpected.xy),
                        vec2(8.0 / amethystF_viewWidth, 8.0 / amethystF_viewHeight) * abs(amethystExpected.w)))) {
                // Only shifted on screen by less than a few pixels: the pack's anti-aliasing jitter. The shift
                // carries over and the depth stays exactly the game's.
            #ifdef AMETHYST_DISTANT
                // Except on distant terrain, which the game drew unshifted and is seen at grazing angles: there a
                // shifted face's depth misses the game's by more than the depth bias, so pixels the depth test
                // drops change every frame and far land sparkles. Unshifted, it matches the game's exactly.
                gl_Position = amethystExact;
            #else
                gl_Position = vec4(amethystExact.xy + (gl_Position.xy / gl_Position.w
                    - amethystExpected.xy / amethystExpected.w) * amethystExact.w, amethystExact.zw);
            #endif
            } else {
                gl_Position = amethystProjMat * (AMETHYST_PACK_PROJECTION_INVERSE * gl_Position);
            }
        """;

    /**
     * Packs lower and raise the water's surface with waves, but not that of distant water. Seen across the last chunks,
     * the step between the two let the sea floor through as a thin dark line on Complementary Reimagined. Waves this
     * far away are smaller than a pixel, so they calm down before the real water ends.
     */
    static final String CALM_WATER = """
            #ifdef DISTANT_HORIZONS
            gl_Position = mix(gl_Position, amethystExact, smoothstep(0.5, 0.75, length(amethystModel.xz) / amethystF_far));
            #endif
        """;

    private static final Pattern GEOMETRY_INPUT_LAYOUT = Pattern.compile(
        "(?m)^[ \\t]*layout\\s*\\(\\s*(?:points|lines|lines_adjacency|triangles|triangles_adjacency)\\s*\\)\\s*in\\s*;");
    private static final Pattern EMIT_VERTEX = Pattern.compile("\\bEmitVertex\\s*\\(\\s*\\)");

    private static final Pattern PLAIN_TYPE = Pattern.compile("(?:float|double|int|uint|bool|[dibu]?vec[234]|d?mat[234](?:x[234])?)");
    /** Built-in functions of GLSL 4.5 that old packs define themselves, with how many parameters they take. */
    private static final Map<String, Integer> BUILT_INS = Map.ofEntries(
        Map.entry("sinh", 1), Map.entry("cosh", 1), Map.entry("tanh", 1), Map.entry("asinh", 1), Map.entry("acosh", 1),
        Map.entry("atanh", 1), Map.entry("round", 1), Map.entry("roundEven", 1), Map.entry("trunc", 1),
        Map.entry("isnan", 1), Map.entry("isinf", 1), Map.entry("inverse", 1), Map.entry("transpose", 1),
        Map.entry("determinant", 1), Map.entry("bitCount", 1), Map.entry("findLSB", 1), Map.entry("findMSB", 1),
        Map.entry("bitfieldReverse", 1), Map.entry("floatBitsToInt", 1), Map.entry("floatBitsToUint", 1),
        Map.entry("intBitsToFloat", 1), Map.entry("uintBitsToFloat", 1), Map.entry("packUnorm2x16", 1),
        Map.entry("unpackUnorm2x16", 1), Map.entry("packSnorm2x16", 1), Map.entry("unpackSnorm2x16", 1),
        Map.entry("packUnorm4x8", 1), Map.entry("unpackUnorm4x8", 1), Map.entry("packSnorm4x8", 1),
        Map.entry("unpackSnorm4x8", 1), Map.entry("packHalf2x16", 1), Map.entry("unpackHalf2x16", 1),
        Map.entry("fma", 3), Map.entry("outerProduct", 2));

    private static final Pattern FUNCTION = Pattern.compile("\\b(\\w+)\\s+(\\w+)\\s*\\(([^()]*)\\)\\s*\\{");

    /**
     * Removes a function definition that repeats an earlier one's signature. Packs often define one overload for
     * {@code sampler2D} and one for {@code sampler2DShadow}, which become the same once shadow samplers are
     * plain samplers; the first is kept.
     */
    static String dropDuplicateFunctions(String body) {
        var seen = new HashSet<String>();
        var out = new StringBuilder();
        int depth = 0;
        int copied = 0;
        // A commented example must not claim a signature or affect brace depth (Eclipse, MakeUp).
        var code = new String(maskedCode(body));
        var matcher = FUNCTION.matcher(code);
        int search = 0;
        while (search < body.length() && matcher.find(search)) {
            // Track brace depth up to this match, so only top-level definitions count.
            for (int k = copied; k < matcher.start(); k++) {
                char c = code.charAt(k);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth = Math.max(0, depth - 1);
                }
            }
            out.append(body, copied, matcher.start());
            copied = matcher.start();
            int end = matchBrace(code, matcher.end() - 1);
            if (depth == 0 && end > 0 && !matcher.group(1).equals("return") && !matcher.group(1).equals("else")) {
                String params = matcher.group(3).replace("sampler2DShadow", "sampler2D")
                    .replaceAll("\\b(in|out|inout|const|highp|mediump|lowp)\\b", "");
                var types = new StringBuilder();
                boolean plain = true;
                int count = 0;
                for (String param : params.split(",")) {
                    var words = param.trim().split("\\s+");
                    if (words[0].isEmpty()) {
                        continue;
                    }
                    count++;
                    plain &= PLAIN_TYPE.matcher(words[0]).matches() && !param.contains("[");
                    types.append(words[0]).append(param.contains("[") ? "[]" : "").append(',');
                }
                String key = matcher.group(2) + "(" + types + ")";
                // Packs written for old OpenGL bring their own copy of functions GLSL gained later, such as tanh.
                // Defining a built-in again is an error now, and the built-in does the same.
                Integer arity = BUILT_INS.get(matcher.group(2));
                boolean builtIn = arity != null && arity == count && plain;
                if (builtIn || !seen.add(key)) {
                    copied = end + 1;
                    search = copied;
                    continue;
                }
                // Copy the whole definition; its inner braces leave the depth unchanged.
                out.append(body, copied, end + 1);
                copied = end + 1;
                search = copied;
                continue;
            }
            search = matcher.end();
        }
        out.append(body, copied, body.length());
        return out.toString();
    }

    private static int matchBrace(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------------------------------------------------
    // Custom uniforms

    private static final Pattern CUSTOM = Pattern.compile("^\\s*(uniform|variable)\\.(\\w+)\\.(\\w+)\\s*=\\s*(.+?)\\s*$");

    /**
     * Reads the custom uniforms and variables of a pack's {@code shaders.properties}, already preprocessed, and
     * turns each expression into GLSL. Values that change slowly over time, {@code smooth()}, follow their
     * input at once. Expressions Amethyst cannot read are left out and reported in {@code failed}.
     */
    static List<Custom> customUniforms(String properties, List<String> failed) {
        var result = new ArrayList<Custom>();
        if (properties == null) {
            return result;
        }
        var smoothed = new ArrayList<Custom>();
        var types = new HashMap<String, String>();
        for (var uniform : UNIFORMS) {
            types.put(uniform[1], uniform[0]);
        }
        for (String line : PackProperties.joinLines(properties)) {
            var match = CUSTOM.matcher(line);
            if (!match.matches()) {
                continue;
            }
            String type = match.group(2);
            String name = match.group(3);
            if (types.containsKey(name) && !result.stream().anyMatch(c -> c.name().equals(name))) {
                // A pack can not override the values Amethyst provides.
                continue;
            }
            if (!Set.of("float", "int", "bool", "vec2", "vec3", "vec4").contains(type)) {
                failed.add(name);
                continue;
            }
            int before = smoothed.size();
            try {
                String expression = new Expression(match.group(4), types, smoothed).parse();
                result.addAll(smoothed.subList(before, smoothed.size()));
                String typed = switch (type) {
                    case "bool" -> "(" + expression + ") != 0.0";
                    case "float" -> "float(" + expression + ")";
                    case "int" -> "int(" + expression + ")";
                    default -> type + "(" + expression + ")";
                };
                result.removeIf(custom -> custom.name().equals(name));
                result.add(new Custom(type, name, typed));
                types.put(name, type);
            } catch (RuntimeException exception) {
                failed.add(name);
                smoothed.subList(before, smoothed.size()).clear();
            }
        }
        return result;
    }

    /** Turns one custom uniform expression into GLSL where every number is a float and truth is 0 or 1. */
    private static final class Expression {
        private final String text;
        private final Map<String, String> types;
        private final List<Custom> smoothed;
        private int at;

        private static final Set<String> frame = new HashSet<>();

        static {
            for (var uniform : UNIFORMS) {
                frame.add(uniform[1]);
            }
        }

        Expression(String text, Map<String, String> types, List<Custom> smoothed) {
            this.smoothed = smoothed;
            text = text.trim();
            this.text = text.endsWith(";") ? text.substring(0, text.length() - 1) : text;
            this.types = types;
        }

        String parse() {
            String value = or();
            skip();
            if (at != text.length()) {
                throw new IllegalArgumentException("Unexpected " + text.substring(at));
            }
            return value;
        }

        private String or() {
            String value = and();
            while (take("||")) {
                value = "float((" + value + ") != 0.0 || (" + and() + ") != 0.0)";
            }
            return value;
        }

        private String and() {
            String value = equality();
            while (take("&&")) {
                value = "float((" + value + ") != 0.0 && (" + equality() + ") != 0.0)";
            }
            return value;
        }

        private String equality() {
            String value = relation();
            while (true) {
                if (take("==")) {
                    value = "float((" + value + ") == (" + relation() + "))";
                } else if (take("!=")) {
                    value = "float((" + value + ") != (" + relation() + "))";
                } else {
                    return value;
                }
            }
        }

        private String relation() {
            String value = additive();
            while (true) {
                String op = take("<=") ? "<=" : take(">=") ? ">=" : take("<") ? "<" : take(">") ? ">" : null;
                if (op == null) {
                    return value;
                }
                value = "float((" + value + ") " + op + " (" + additive() + "))";
            }
        }

        private String additive() {
            String value = multiplicative();
            while (true) {
                if (take("+")) {
                    value = "(" + value + " + " + multiplicative() + ")";
                } else if (take("-")) {
                    value = "(" + value + " - " + multiplicative() + ")";
                } else {
                    return value;
                }
            }
        }

        private String multiplicative() {
            String value = unary();
            while (true) {
                if (take("*")) {
                    value = "(" + value + " * " + unary() + ")";
                } else if (take("/")) {
                    value = "(" + value + " / " + unary() + ")";
                } else if (take("%")) {
                    value = "mod(" + value + ", " + unary() + ")";
                } else {
                    return value;
                }
            }
        }

        private String unary() {
            if (take("!")) {
                return "float((" + unary() + ") == 0.0)";
            }
            if (take("-")) {
                return "(-" + unary() + ")";
            }
            if (take("+")) {
                return unary();
            }
            return postfix(primary());
        }

        private String postfix(String value) {
            // Matrix elements, written m.column.row
            while (peek(".") && at + 3 < text.length() && Character.isDigit(text.charAt(at + 1))
                    && text.charAt(at + 2) == '.' && Character.isDigit(text.charAt(at + 3))) {
                value = "(" + value + ")[" + text.charAt(at + 1) + "][" + text.charAt(at + 3) + "]";
                at += 4;
            }
            while (peek(".") && at + 1 < text.length() && Character.isLetter(text.charAt(at + 1))) {
                at++;
                int start = at;
                while (at < text.length() && Character.isLetter(text.charAt(at))) {
                    at++;
                }
                value = "(" + value + ")." + text.substring(start, at);
            }
            return value;
        }

        private String primary() {
            skip();
            if (take("(")) {
                String value = or();
                expect(")");
                return "(" + value + ")";
            }
            int start = at;
            if (at < text.length() && (Character.isDigit(text.charAt(at)) || text.charAt(at) == '.')) {
                while (at < text.length() && (Character.isDigit(text.charAt(at)) || text.charAt(at) == '.'
                        || text.charAt(at) == 'e' || text.charAt(at) == 'E'
                        || (text.charAt(at) == '-' || text.charAt(at) == '+') && (text.charAt(at - 1) == 'e'
                            || text.charAt(at - 1) == 'E'))) {
                    at++;
                }
                String number = text.substring(start, at);
                double value = Double.parseDouble(number);
                return Double.toString(value);
            }
            while (at < text.length() && (Character.isLetterOrDigit(text.charAt(at)) || text.charAt(at) == '_')) {
                at++;
            }
            String name = text.substring(start, at);
            if (name.isEmpty()) {
                throw new IllegalArgumentException("Expected a value in " + text);
            }
            if (take("(")) {
                var args = new ArrayList<String>();
                if (!take(")")) {
                    do {
                        args.add(or());
                    } while (take(","));
                    expect(")");
                }
                return call(name, args);
            }
            return variable(name);
        }

        private String call(String name, List<String> args) {
            return switch (name) {
                case "if" -> {
                    // if(condition, value, [condition, value, ...], otherwise)
                    String result = args.size() % 2 == 1 ? args.getLast() : "0.0";
                    for (int i = args.size() - (args.size() % 2 == 1 ? 3 : 2); i >= 0; i -= 2) {
                        result = "((" + args.get(i) + ") != 0.0 ? (" + args.get(i + 1) + ") : (" + result + "))";
                    }
                    yield result;
                }
                case "smooth" -> smooth(args);
                case "in" -> {
                    var out = new StringBuilder("float(false");
                    for (int i = 1; i < args.size(); i++) {
                        out.append(" || (").append(args.getFirst()).append(") == (").append(args.get(i)).append(")");
                    }
                    yield out.append(")").toString();
                }
                case "between" -> "float((" + args.get(0) + ") >= (" + args.get(1) + ") && (" + args.get(0)
                    + ") <= (" + args.get(2) + "))";
                case "equals" -> "float(abs((" + args.get(0) + ") - (" + args.get(1) + ")) <= (" + args.get(2) + "))";
                case "min", "max" -> {
                    String result = args.getFirst();
                    for (int i = 1; i < args.size(); i++) {
                        result = name + "(" + result + ", " + args.get(i) + ")";
                    }
                    yield result;
                }
                case "frac" -> "fract(" + String.join(", ", args) + ")";
                case "signum" -> "sign(" + String.join(", ", args) + ")";
                case "torad" -> "radians(" + String.join(", ", args) + ")";
                case "todeg" -> "degrees(" + String.join(", ", args) + ")";
                case "fmod" -> "mod(" + String.join(", ", args) + ")";
                case "hypot" -> "length(vec2(" + String.join(", ", args) + "))";
                case "random" -> "fract(sin(amethystF_frameTimeCounter * 12.9898) * 43758.5453)";
                case "sin", "cos", "tan", "asin", "acos", "atan", "pow", "sqrt", "exp", "exp2", "log", "log2", "abs",
                    "floor", "ceil", "round", "clamp", "mix", "step", "smoothstep", "length", "distance", "dot",
                    "cross", "normalize", "sign", "fract", "mod", "vec2", "vec3", "vec4", "float" ->
                    name + "(" + String.join(", ", args) + ")";
                case "int" -> "float(int(" + String.join(", ", args) + "))";
                default -> throw new IllegalArgumentException("Unknown function " + name);
            };
        }

        /**
         * {@code smooth([id,] value[, up[, down]])}: follows the value, half of the way in a tenth of these seconds. The
         * value and both times become values of their own, which {@link #SMOOTH_FRAGMENT} reads once a frame.
         */
        private String smooth(List<String> args) {
            var rest = new ArrayList<>(args);
            if (rest.size() == 4 || rest.size() == 2 && text.matches("(?s).*\\bsmooth\\s*\\(\\s*\\d+\\s*,.*")) rest.removeFirst();
            String up = rest.size() > 1 ? rest.get(1) : "1.0", down = rest.size() > 2 ? rest.get(2) : up;
            if (smoothed.size() == MAX_SMOOTHED) return rest.getFirst();
            smoothed.add(new Custom("vec3", SMOOTH_TARGET + smoothed.size(), "vec3(" + rest.getFirst() + ", " + up + ", "
                + down + ")"));
            return "amethystSmoothed(" + (smoothed.size() - 1) + ")";
        }

        private String variable(String name) {
            switch (name) {
                case "pi", "PI" -> {
                    return "3.14159265358979";
                }
                case "true" -> {
                    return "1.0";
                }
                case "false" -> {
                    return "0.0";
                }
                default -> {
                }
            }
            String type = types.get(name);
            if (type == null && peek(".")) {
                return "vec4(0.0)";
            }
            if (type == null) {
                // Constants for biomes, or values Amethyst does not track yet.
                var constant = PackBiome.constant(name);
                return constant == null ? "0.0" : constant + ".0";
            }
            String reference = frame.contains(name) ? "amethystF_" + name : "amethystC_" + name;
            return switch (type) {
                case "int", "bool" -> "float(" + reference + ")";
                case "ivec2" -> "vec2(" + reference + ")";
                case "ivec3" -> "vec3(" + reference + ")";
                default -> reference;
            };
        }

        private void skip() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }

        private boolean peek(String token) {
            skip();
            return text.startsWith(token, at);
        }

        private boolean take(String token) {
            if (peek(token)) {
                // "<" must not swallow "<=", and "|" or "&" are not operators on their own here.
                at += token.length();
                return true;
            }
            return false;
        }

        private void expect(String token) {
            if (!take(token)) {
                throw new IllegalArgumentException("Expected " + token + " in " + text);
            }
        }
    }
}
