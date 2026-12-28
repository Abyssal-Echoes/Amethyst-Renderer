package dev.voidclient.amethyst;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Translates every program of the shader packs in the folder named by {@code AMETHYST_PACKS} and writes them to
 * {@code build/translated-packs}, so they can be checked with a GLSL compiler. Skipped when the variable is unset.
 */
class PackDumpTest {
    /** As the renderer translates a program on a GPU with a geometry stage. */
    private static PackTranslator.Program translate(ShaderPack.Stage stage, String defines, PackTranslator.Mode mode,
            List<PackTranslator.Custom> customs) {
        if (stage.geometry() != null && mode.world()) {
            return PackTranslator.translate(stage.vertex(), stage.geometry(), stage.fragment(), defines, mode, customs,
                stage.version());
        }
        return PackTranslator.translate(stage.vertex(), stage.fragment(), defines, mode, customs, stage.version());
    }

    /** The macros of a game on a graphics card of AMETHYST_PACK_VENDOR: NVIDIA, AMD, INTEL or none. */
    private static Map<String, String> standard() {
        var defines = new LinkedHashMap<>(PackTranslator.STANDARD_DEFINES);
        String vendor = System.getenv("AMETHYST_PACK_VENDOR");
        if (vendor != null) defines.putAll(PackTranslator.graphicsCard(vendor, vendor));
        // As for packs with separateAo, which most have.
        defines.put("AMETHYST_AO_LEVEL", "1.0");
        defines.put("AMETHYST_SEPARATE_AO", "");
        return defines;
    }

    @Test
    void dumpsPacks() throws IOException {
        String folder = System.getenv("AMETHYST_PACKS");
        Assumptions.assumeTrue(folder != null);
        // As in game with distant terrain on.
        var defines = new LinkedHashMap<>(standard());
        defines.put("DISTANT_HORIZONS", "");

        try (var packs = Files.list(Path.of(folder))) {
            for (var path : packs.toList()) {
                String name = path.getFileName().toString();
                if (!name.endsWith(".zip")) {
                    continue;
                }
                try (var zip = FileSystems.newFileSystem(path)) {
                    Path root;
                    try (var walk = Files.walk(zip.getPath("/"), 3)) {
                        root = walk.filter(p -> p.getFileName() != null && p.getFileName().toString().equals("shaders"))
                            .findFirst().orElse(null);
                    }
                    if (root == null) {
                        continue;
                    }
                    ShaderPack.Source source = ShaderPack.source(root);
                    var pack = ShaderPack.read(name, source, "minecraft:overworld", defines);
                    var failed = new ArrayList<String>();
                    var customs = PackTranslator.customUniforms(pack.properties, failed);
                    var out = Path.of(System.getenv().getOrDefault("AMETHYST_PACK_DUMP", "build/translated-packs"),
                        name.substring(0, name.length() - 4));
                    Files.createDirectories(out);
                    Files.writeString(out.resolve("report.txt"), "folder=" + pack.folder + "\ncustoms=" + customs.size()
                        + "\nfailed customs=" + failed + "\nmissing=" + pack.missingIncludes + "\nterrain="
                        + (pack.terrain == null ? null : pack.terrain.name()) + "\noptions=" + pack.options.options().size()
                        + "\nchosen=" + pack.options.chosen() + "\nswitched off=" + pack.switchedOff + "\ndisabled="
                        + pack.disabled + "\ncompute=" + pack.computePrograms + "\nunsupported="
                        + pack.directives.unsupported + "\nstage textures=" + pack.directives.stageTextures
                        + "\ncustom textures=" + pack.directives.customTextures + "\nnoise=" + pack.directives.noise
                        + "\ntexture files=" + pack.textureFiles.keySet() + "\nsizes=" + pack.directives.bufferSizes.keySet()
                        + "\nflips=" + pack.directives.flips + "\nblends=" + pack.directives.blends + "\nalpha="
                        + pack.directives.alphaTests + "\nswitches=" + pack.directives.switches + "\nscreens="
                        + pack.directives.screens.keySet() + "\nsliders=" + pack.directives.sliders.size()
                        + "\nprofiles=" + pack.directives.profiles.keySet() + "\nlang=" + pack.lang.size()
                        + "\nunsupported programs=" + pack.unsupported + "\n");
                    PackTranslator.STORAGE.set(PackTranslator.Storage.of(pack.directives.images.values()));
                    for (var entry : pack.computes.entrySet()) {
                        for (var compute : entry.getValue()) {
                            var program = PackTranslator.translateCompute(compute.source(),
                                PackTranslator.defineLines(standard()) + PackTranslator.defineLines(pack.features) + "#define DISTANT_HORIZONS\n", customs,
                                compute.version());
                            Files.writeString(out.resolve(compute.name() + ".comp"), program.fragment()
                                + (program.unsupportedSampler() == null ? "" : "\n// UNSUPPORTED " + program.unsupportedSampler())
                                + "\n// workGroups " + Arrays.toString(PackTranslator.workGroups(compute.source()))
                                + " render " + Arrays.toString(PackTranslator.workGroupsRender(compute.source())) + "\n");
                        }
                    }
                    var stages = new ArrayList<>(pack.stages);
                    stages.addAll(pack.prepareStages);
                    stages.removeIf(stage -> stage.fragment() == null);
                    for (var world : new ShaderPack.Stage[] {pack.water, pack.sky, pack.shadow}) {
                        if (world != null) {
                            stages.add(world);
                        }
                    }
                    if (pack.terrain != null) {
                        stages.add(pack.terrain);
                    }
                    for (var stage : stages) {
                        var mode = stage == pack.terrain ? PackTranslator.Mode.TERRAIN
                            : stage == pack.water ? PackTranslator.Mode.WATER
                            : stage == pack.sky ? PackTranslator.Mode.SKY
                            : stage == pack.shadow ? PackTranslator.Mode.SHADOW
                            : stage.name().equals("final") ? PackTranslator.Mode.FINAL : PackTranslator.Mode.FULLSCREEN;
                        var program = translate(stage, PackTranslator.defineLines(standard()) + PackTranslator.defineLines(pack.features) + "#define DISTANT_HORIZONS\n", mode, customs);
                        if (program.geometry() != null) {
                            Files.writeString(out.resolve(stage.name() + ".geom"), program.geometry());
                        }
                        Files.writeString(out.resolve(stage.name() + ".vert"), program.vertex());
                        Files.writeString(out.resolve(stage.name() + ".frag"), program.fragment()
                            + (program.unsupportedSampler() == null ? "" : "\n// UNSUPPORTED " + program.unsupportedSampler() + "\n"));
                    }
                    // The entity, hand and weather programs, under the names of the modes they run in.
                    var extra = new LinkedHashMap<String, Object[]>();
                    if (pack.water == null && pack.waterStage() != null) {
                        extra.put("water_fallback", new Object[] {pack.waterStage(), PackTranslator.Mode.WATER});
                    }
                    if (!pack.programs.containsKey("dh_water") && pack.distantWaterStage() != null) {
                        extra.put("dh_water_fallback", new Object[] {pack.distantWaterStage(), PackTranslator.Mode.DH_WATER});
                    }
                    if (pack.entities != null) {
                        extra.put("entities", new Object[] {pack.entities, PackTranslator.Mode.ENTITY});
                        extra.put("entities_translucent", new Object[] {pack.entities, PackTranslator.Mode.ENTITY_TRANSLUCENT});
                    }
                    if (pack.hand != null) {
                        extra.put("hand", new Object[] {pack.hand, PackTranslator.Mode.ENTITY});
                    }
                    if (pack.weather != null) {
                        extra.put("weather", new Object[] {pack.weather, PackTranslator.Mode.WEATHER});
                    }
                    if (pack.terrain != null) {
                        extra.put("distant", new Object[] {pack.terrain, PackTranslator.Mode.LOD});
                    }
                    if (pack.shadow != null) {
                        extra.put("shadow_entities", new Object[] {pack.shadowPrograms.get("shadow_entities"),
                            PackTranslator.Mode.SHADOW_ENTITY});
                        extra.put("shadow_block", new Object[] {pack.shadowPrograms.get("shadow_block"),
                            PackTranslator.Mode.SHADOW_ENTITY});
                        extra.put("shadow_cutout", new Object[] {pack.shadowPrograms.get("shadow_cutout"),
                            PackTranslator.Mode.SHADOW});
                        extra.put("shadow_water", new Object[] {pack.shadowPrograms.get("shadow_water"),
                            PackTranslator.Mode.SHADOW});
                    }
                    // The other world programs, each with the first program of its fallback chain the pack has.
                    Object[][] others = {
                        {"line", PackTranslator.Mode.LINE, new String[] {"gbuffers_line", "gbuffers_basic"}},
                        {"damaged", PackTranslator.Mode.DAMAGED, new String[] {"gbuffers_damagedblock", "gbuffers_terrain",
                            "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"}},
                        {"particles", PackTranslator.Mode.PARTICLES, new String[] {"gbuffers_particles", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"}},
                        {"particles_translucent", PackTranslator.Mode.PARTICLES_TRANSLUCENT, new String[] {"gbuffers_particles_translucent", "gbuffers_particles", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"}},
                        {"celestial", PackTranslator.Mode.CELESTIAL, new String[] {"gbuffers_skytextured", "gbuffers_textured", "gbuffers_basic"}},
                        {"beacon", PackTranslator.Mode.BEACON, new String[] {"gbuffers_beaconbeam", "gbuffers_textured", "gbuffers_basic"}},
                        {"glint", PackTranslator.Mode.GLINT, new String[] {"gbuffers_armor_glint", "gbuffers_textured", "gbuffers_basic"}},
                        {"glint_shared", PackTranslator.Mode.GLINT_SHARED, new String[] {"gbuffers_armor_glint", "gbuffers_textured", "gbuffers_basic"}},
                        {"eyes", PackTranslator.Mode.EYES, new String[] {"gbuffers_spidereyes", "gbuffers_textured", "gbuffers_basic"}},
                        {"block", PackTranslator.Mode.BLOCK, new String[] {"gbuffers_block", "gbuffers_terrain"}},
                        {"clouds", PackTranslator.Mode.CLOUDS, new String[] {"gbuffers_clouds", "gbuffers_textured", "gbuffers_basic"}},
                        {"dh_terrain", PackTranslator.Mode.DH_TERRAIN, new String[] {"dh_terrain"}},
                        {"dh_water", PackTranslator.Mode.DH_WATER, new String[] {"dh_water"}},
                    };
                    for (var other : others) {
                        var stage = pack.firstOf((String[]) other[2]);
                        if (stage != null) {
                            extra.put((String) other[0], new Object[] {stage, other[1]});
                        }
                    }
                    for (var entry : extra.entrySet()) {
                        var stage = (ShaderPack.Stage) entry.getValue()[0];
                        var program = translate(stage, PackTranslator.defineLines(standard()) + PackTranslator.defineLines(pack.features) + "#define DISTANT_HORIZONS\n",
                            (PackTranslator.Mode) entry.getValue()[1], customs);
                        if (program.geometry() != null) {
                            Files.writeString(out.resolve("amethyst_" + entry.getKey() + ".geom"), program.geometry());
                        }
                        Files.writeString(out.resolve("amethyst_" + entry.getKey() + ".vert"), program.vertex());
                        Files.writeString(out.resolve("amethyst_" + entry.getKey() + ".frag"), program.fragment());
                        if (entry.getKey().equals("dh_terrain") || entry.getKey().equals("distant")) {
                            Files.writeString(out.resolve("keeps_" + entry.getKey() + ".txt"),
                                "" + PackTranslator.keepsPlaces(program.vertex()));
                            var depth = PackTranslator.depthOnly(program, true);
                            if (depth != null) {
                                Files.writeString(out.resolve("amethyst_" + entry.getKey() + "_depth.vert"), depth.vertex());
                                Files.writeString(out.resolve("amethyst_" + entry.getKey() + "_depth.frag"), depth.fragment());
                            }
                        }
                        var far = PackTranslator.far(program);
                        if (far != null) {
                            Files.writeString(out.resolve("amethyst_" + entry.getKey() + "_far.vert"), far.vertex());
                            Files.writeString(out.resolve("amethyst_" + entry.getKey() + "_far.frag"), far.fragment());
                        }
                    }
                } finally {
                    PackTranslator.STORAGE.remove();
                }
            }
        }
    }
}
