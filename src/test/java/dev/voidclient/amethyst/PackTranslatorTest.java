package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class PackTranslatorTest {
    @Test
    void bindsFocusHistoryOnlyWhenRead() {
        String declared="uniform float centerDepthSmooth, frameTime;\n";
        var unused=PackTranslator.translate(null, declared+"void main(){gl_FragColor=vec4(frameTime);}", "", false);
        assertFalse(unused.samplers().contains(PackTranslator.FOCUS_SAMPLER));
        var direct=PackTranslator.translate(null, declared+"void main(){gl_FragColor=vec4(centerDepthSmooth);}", "", false);
        assertTrue(direct.samplers().contains(PackTranslator.FOCUS_SAMPLER));
        assertTrue(direct.fragment().contains("#define amethystF_centerDepthSmooth (texelFetch("));
        var compute=PackTranslator.translateCompute("layout(local_size_x=1) in;\n"+declared
            +"void main(){float v=centerDepthSmooth;}", "", List.of(), 450);
        assertTrue(compute.samplers().contains(PackTranslator.FOCUS_SAMPLER));
        var custom=PackTranslator.translate(null,"uniform float focal;\nvoid main(){gl_FragColor=vec4(focal);}",
            "",PackTranslator.Mode.FINAL,List.of(new PackTranslator.Custom("float","focal","amethystF_centerDepthSmooth")),450);
        assertTrue(custom.samplers().contains(PackTranslator.FOCUS_SAMPLER));
    }

    @Test
    void bindsEveryImageInAGroupedStorageDeclaration() {
        var problems = new ArrayList<String>();
        PackTranslator.STORAGE.set(new PackTranslator.Storage(Map.of("flood", 0, "other", 1), Map.of()));
        try {
            String result = PackTranslator.storageDeclarations(
                "layout(rgba16f, binding=0) writeonly uniform image3D flood, other;", problems);
            assertTrue(problems.isEmpty());
            assertTrue(result.contains("binding = " + PackStorage.CUSTOM_IMAGES + ", rgba16f) writeonly uniform image3D flood;"));
            assertTrue(result.contains("binding = " + (PackStorage.CUSTOM_IMAGES + 1) + ", rgba16f) writeonly uniform image3D other;"));
        } finally {
            PackTranslator.STORAGE.remove();
        }
    }

    @Test
    void storageBufferMacroQualifiersKeepTheirAmethystDescriptorSet() {
        String shader = """
            #define SSBO_QUALIFIER readonly
            #define ALIAS SSBO_QUALIFIER
            layout(std430, binding = 0) ALIAS buffer blockDataBuffer { uvec4 data[]; } blockDataSSBO;
            layout(binding = 3, set = 5, std430) readonly restrict buffer Literal { uint data[]; } literal;
            layout(set = 1, std430, binding = 2) buffer Already { float raw[]; } already;
            layout(std430) SSBO_QUALIFIER buffer DefaultBinding { uint data[]; } defaults;
            layout(binding = 9, std430) SSBO_QUALIFIER buffer Unsupported { uint data[]; } unsupported;
            layout(binding = 7, std140) uniform Ubo { float value; } ubo;
            layout(binding = 4) uniform samplerBuffer samplerData;
            layout(binding = 5) in vec4 bufferNamedVariable;
            // layout(binding = 6, std430) ALIAS buffer Comment { int data; } comment;
            /* layout(binding = 6, std430) ALIAS buffer BlockComment { int data; } ignored; */
            layout(std430, binding = 0) SSBO_QUALIFIER buffer notABlock;
            """;
        var problems = new ArrayList<String>();
        String translated = PackTranslator.storageDeclarations(shader, problems);
        assertEquals(List.of("buffer Unsupported"), problems);
        assertTrue(translated.contains("#define SSBO_QUALIFIER readonly"));
        assertTrue(translated.contains("#define ALIAS SSBO_QUALIFIER"));
        assertTrue(translated.contains("layout(set = 1, binding = 0, std430) ALIAS buffer blockDataBuffer {"));
        assertTrue(translated.contains("layout(set = 1, binding = 3, std430) readonly restrict buffer Literal {"));
        assertTrue(translated.contains("layout(set = 1, binding = 2, std430) buffer Already {"));
        assertTrue(translated.contains("layout(set = 1, binding = 0, std430) SSBO_QUALIFIER buffer DefaultBinding {"));
        for (String line : shader.lines().toList()) {
            if (line.contains("Unsupported") || line.contains("Ubo") || line.contains("samplerData")
                    || line.contains("bufferNamedVariable") || line.contains("Comment") || line.contains("notABlock")) {
                assertTrue(translated.contains(line), line);
            }
        }
        // The macro itself continues to decide read/write access, even if a different stage uses it for writes.
        String writer = shader.replace("#define SSBO_QUALIFIER readonly", "#define SSBO_QUALIFIER writeonly");
        assertTrue(PackTranslator.storageDeclarations(writer, new ArrayList<>())
            .contains("#define SSBO_QUALIFIER writeonly"));
    }

    @Test
    void duplicateShadowColorAliasesUseOneDescriptor() {
        var program = PackTranslator.translate(null,
            "uniform sampler2D shadowcolor, shadowcolor0;\nvoid main(){ gl_FragColor = texture2D(shadowcolor, vec2(0.0)) + texture2D(shadowcolor0, vec2(0.0)); }",
            "", false);
        assertTrue(program.samplers().equals(List.of("shadowcolor0")));
    }

    @Test
    void commentedHelpersDoNotHideRealDefinitions() {
        String source = """
            // float DH_ld(float x) { return x; }
            /* } vec3 custom_sigmoid(vec3 color) { return color; } { */
            #define DUMMY(x) { x
            float DH_ld(float x) { /* } */ return 3.0 * x; }
            vec3 custom_sigmoid(vec3 color) { return color * color; }
            float DH_ld(float y) { return 7.0; }
            """;
        String translated = PackTranslator.dropDuplicateFunctions(source);
        assertTrue(translated.contains("return 3.0 * x;"), translated);
        assertTrue(translated.contains("return color * color;"), translated);
        assertFalse(translated.contains("return 7.0;"), translated);
    }

    @Test
    void packLineWidthLeavesMinecraftVertexBindingIntact() {
        var program = PackTranslator.translate("""
            const float LineWidth = 2.5;
            void main() {
                gl_Position = ftransform();
                gl_Position.x += gl_VertexID % 2 == 0 ? LineWidth : -LineWidth;
            }
            """, "void main(){ gl_FragColor = vec4(1); }", "", PackTranslator.Mode.LINE, List.of(), 330);
        String vertex = program.vertex();
        assertTrue(vertex.contains("layout(location = 3) in float LineWidth;"), vertex);
        assertTrue(vertex.contains("const float amethystPackLineWidth = 2.5;"), vertex);
        assertTrue(vertex.contains("? amethystPackLineWidth : -amethystPackLineWidth"), vertex);
        assertFalse(vertex.contains("vec2 amethystLineOffset"), vertex);
    }

    @Test
    void groupedSamplerDoesNotShadowTextureFunction() {
        for (String names : List.of("texture, noisetex", "noisetex, texture")) {
            var program = PackTranslator.translate(null, "uniform sampler2D " + names + ";\n"
                + "void main(){ gl_FragColor = texture(texture, vec2(0)) + texture(noisetex, vec2(1)); }",
                "", PackTranslator.Mode.DH_WATER, List.of(), 330);
            assertTrue(program.samplers().contains("gtexture"));
            assertTrue(program.samplers().contains("noisetex"));
            assertFalse(program.samplers().contains("texture"));
            assertTrue(program.fragment().contains("texture(gtexture, vec2(0))"), program.fragment());
        }
    }

    @Test
    void structVaryingSurvivesAnyVaryingSet() {
        // Photon's voxy-support water program: with this set of varyings, removing the struct from the sorted map
        // once moved another varying's name into its entry, and the struct lost its members between the stages.
        String varyings = """
            struct OverworldFogParameters {
                vec3 rayleigh_scattering_coeff;
                vec3 mie_scattering_coeff;
                vec3 mie_extinction_coeff;
            };
            %1$s vec2 uv;
            %1$s vec2 light_levels;
            %1$s vec3 position_view;
            %1$s vec3 position_scene;
            %1$s vec4 tint;
            flat %1$s uint material_mask;
            flat %1$s mat3 tbn;
            %1$s vec2 atlas_tile_coord;
            %1$s vec3 position_tangent;
            flat %1$s vec2 atlas_tile_offset;
            flat %1$s vec2 atlas_tile_scale;
            flat %1$s OverworldFogParameters fog_params;
            """;
        var program = PackTranslator.translate(varyings.formatted("out")
            + "void main() { fog_params.mie_extinction_coeff = vec3(1.0); gl_Position = ftransform(); }",
            varyings.formatted("in") + "void main() { gl_FragColor = vec4(fog_params.mie_extinction_coeff, 1.0); }",
            "", PackTranslator.Mode.FULLSCREEN, List.of(), 330);
        for (String member : List.of("rayleigh_scattering_coeff", "mie_scattering_coeff", "mie_extinction_coeff")) {
            assertTrue(program.vertex().contains("flat out vec3 amethystS_fog_params_" + member + ";"), program.vertex());
            assertTrue(program.fragment().contains("flat in vec3 amethystS_fog_params_" + member + ";"), program.fragment());
            assertTrue(program.fragment().contains("fog_params." + member + " = vec3(amethystS_fog_params_" + member + ");"),
                program.fragment());
        }
    }

    private static String resource(String file) throws IOException {
        try (InputStream in = PackTranslatorTest.class.getResourceAsStream("/amethyst/shaderpack/" + file)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void readsRenderTargets() {
        assertArrayEquals(new int[] {0, 1, 4}, PackTranslator.targets("/* DRAWBUFFERS:014 */"));
        assertArrayEquals(new int[] {2, 10}, PackTranslator.targets("/* RENDERTARGETS: 2,10 */"));
        assertArrayEquals(new int[] {13}, PackTranslator.targets("/* RENDERTARGETS:13 */"));
        assertArrayEquals(new int[] {1, 3}, PackTranslator.targets("/* DRAWBUFFERS:13 */"));
        assertArrayEquals(new int[] {0}, PackTranslator.targets("void main() {}"));
    }

    @Test
    void translatesBuiltInPack() throws IOException {
        var cache = new HashMap<String, String>();
        var out = Path.of("build/translated");
        Files.createDirectories(out);
        for (var name : new String[] {"composite", "composite1", "final"}) {
            String source = PackPreprocessor.process(resource(name + ".fsh"), "/" + name + ".fsh", PackTranslatorTest::resource,
                Map.of("AMETHYST", "")).text();
            var program = PackTranslator.translate(null, source, "#define AMETHYST\n", name.equals("final"));
            Files.writeString(out.resolve(name + ".vsh"), program.vertex());
            Files.writeString(out.resolve(name + ".fsh"), program.fragment());
            assertFalse(program.fragment().contains("#include"));
            assertFalse(program.fragment().contains("gl_FragData"));
            assertFalse(program.fragment().contains("varying"));
            assertTrue(program.fragment().contains("layout(location = 0) in vec2 texcoord;"), program.fragment());
            assertTrue(program.vertex().contains("layout(location = 0) out vec2 texcoord;"), program.vertex());
        }
    }

    @Test
    void translatesClassicProgram() throws IOException {
        String vertex = """
            #version 120
            varying vec4 texcoord;
            varying vec3 lightVector;
            uniform vec3 sunPosition;
            void main() {
                gl_Position = ftransform();
                texcoord = gl_MultiTexCoord0;
                lightVector = normalize(sunPosition);
            }
            """;
        String fragment = """
            #version 120
            #extension GL_EXT_gpu_shader4 : enable
            uniform sampler2D gcolor, gnormal;
            uniform sampler2D depthtex0;
            uniform float customValue;
            varying vec3 lightVector;
            varying vec4 texcoord;
            void main() {
                vec3 color = texture2D(gcolor, texcoord.st).rgb * customValue;
                gl_FragData[0] = vec4(color, 1.0);
                gl_FragData[2] = texture2D(gnormal, texcoord.st);
            }
            /* DRAWBUFFERS:02 */
            """;
        var program = PackTranslator.translate(vertex, fragment, "", false);
        Files.createDirectories(Path.of("build/translated"));
        Files.writeString(Path.of("build/translated/classic.vsh"), program.vertex());
        Files.writeString(Path.of("build/translated/classic.fsh"), program.fragment());
        assertTrue(program.samplers().contains("colortex0"));
        assertTrue(program.samplers().contains("colortex2"));
        assertArrayEquals(new int[] {0, 2}, program.targets());
        // Varyings share locations by name whatever order each stage declares them in.
        assertTrue(program.vertex().contains("layout(location = 0) out vec3 lightVector;"), program.vertex());
        assertTrue(program.fragment().contains("layout(location = 1) in vec4 texcoord;"), program.fragment());
        assertTrue(program.fragment().contains("float customValue = float(0);"));
        assertTrue(program.fragment().contains("layout(location = 2) out vec4 amethystFragData2;"));
    }

    @Test
    void zeroesPlainDeclarations() {
        String source = String.join("\n",
            "struct Light {",
            "    vec3 color;",
            "};",
            "layout(std430, binding = 0) buffer Data {",
            "    float values;",
            "};",
            "float shared;",
            "// float commented;",
            "#define SIZE 4",
            "void main() {",
            "    vec3 position, direction;",
            "    int steps;",
            "    if (true) {",
            "        mat3 rotation;",
            "    }",
            "    float given = 1.0;",
            "}");
        String out = PackTranslator.zeroInitialized(source);
        assertTrue(out.contains("    vec3 color;"), out);
        assertTrue(out.contains("    float values;"), out);
        assertTrue(out.contains("float shared = float(0);"), out);
        assertTrue(out.contains("// float commented;"), out);
        assertTrue(out.contains("vec3 position = vec3(0), direction = vec3(0);"), out);
        assertTrue(out.contains("int steps = int(0);"), out);
        assertTrue(out.contains("mat3 rotation = mat3(0);"), out);
        assertTrue(out.contains("float given = 1.0;"), out);
    }

    @Test
    void reprojectionOfFarPlaneMovesToDistantTerrain() {
        String view = """
            uniform mat4 gbufferPreviousProjection;
            vec2 Reprojection(vec4 viewPos1) {
                vec4 p = gbufferPreviousProjection * viewPos1;
                return p.xy / p.w * 0.5 + 0.5;
            }
            """;
        String out = PackTranslator.distantReprojection(view);
        assertTrue(out.contains("viewPos1 = amethystDistantPosition(viewPos1);"), out);
        assertTrue(out.contains("uniform sampler2D dhDepthTex1;"), out);
        assertTrue(out.indexOf("vec4 amethystDistantPosition(vec4 view)") < out.indexOf("vec2 Reprojection"), out);

        String screen = view.replace("vec4 viewPos1", "vec3 pos").replace("viewPos1", "vec4(pos, 1.0)");
        assertTrue(PackTranslator.distantReprojection(screen).contains("pos = amethystDistantPosition(pos);"));

        // Packs that reproject distant terrain themselves, and other functions, stay as they are.
        String aware = view + "uniform mat4 dhPreviousProjection;\n";
        assertEquals(aware, PackTranslator.distantReprojection(aware));
        String other = view.replace("Reprojection", "MotionBlur");
        assertEquals(other, PackTranslator.distantReprojection(other));
    }

    @Test
    void programsWithTooManyVaryingsShareLocations() {
        var vertex = new StringBuilder();
        var fragment = new StringBuilder();
        for (int i = 0; i < 31; i++) {
            String type = i % 3 == 0 ? "vec3" : i % 3 == 1 ? "float" : "vec2";
            vertex.append("layout(location = ").append(i).append(") flat out ").append(type).append(" v").append(i).append(";\n");
            fragment.append("layout(location = ").append(i).append(") flat in ").append(type).append(" v").append(i).append(";\n");
        }
        String[] out = PackTranslator.compactLocations(new String[] {vertex + "void main() {\n}\n",
            fragment + "void main() {\n}\n"});
        for (String stage : out) {
            var used = new HashSet<String>();
            var match = Pattern.compile("location = (\\d+)\\) flat (?:in|out) ").matcher(stage);
            while (match.find()) {
                Assertions.assertTrue(Integer.parseInt(match.group(1)) < 28);
                Assertions.assertTrue(used.add(match.group(1)));
            }
        }
        // Every varying still arrives where it left from.
        for (int i = 0; i < 31; i++) {
            var store = Pattern.compile("(amethystShared\\S+) = v" + i + ";").matcher(out[0]);
            if (store.find()) {
                Assertions.assertTrue(out[1].contains(" v" + i + " = " + store.group(1) + ";"));
            } else {
                var direct = Pattern.compile("(layout\\S* = \\d+\\) flat) out (\\w+ v" + i + ";)").matcher(out[0]);
                Assertions.assertTrue(direct.find());
                Assertions.assertTrue(out[1].contains(direct.group(1) + " in " + direct.group(2)));
            }
        }
    }

    @Test
    void smoothedAndBiomeValuesAreKnown() {
        var failed = new java.util.ArrayList<String>();
        var customs = PackTranslator.customUniforms("uniform.float.snowy = smooth(if(biome_category == CAT_ICY, 1.0, 0.0), 30, 10)\n"
            + "uniform.float.other = smooth(2, temperature, 5, 5) + if(biome == BIOME_PLAINS, 1, 0)\nuniform.float.unused = frameTime\n", failed);
        assertTrue(failed.isEmpty());
        assertEquals(2, PackTranslator.smoothed(customs));
        var program = PackTranslator.translate(null, "uniform float snowy;\nvoid main() { gl_FragData[0] = vec4(snowy); }", "",
            PackTranslator.Mode.FULLSCREEN, customs, 330);
        assertTrue(program.samplers().contains(PackTranslator.SMOOTH_SAMPLER));
        assertTrue(program.fragment().contains("amethystC_snowy = float(amethystSmoothed(0))"));
        assertFalse(program.fragment().contains("amethystC_unused"));
        var smoothing = PackTranslator.smoothing("", customs).fragment();
        assertTrue(smoothing.contains("(amethystF_biome_category)) == (7.0)"));
        assertTrue(smoothing.contains(", 30.0, 10.0);"));
        assertTrue(customs.stream().anyMatch(value -> value.expression().contains(PackBiome.number("plains") + ".0")));
    }

    @Test
    void hurtMobsKeepTheirColor() {
        var program = PackTranslator.translate("void main() { gl_Position = ftransform(); }",
            "uniform vec4 entityColor;\nvoid main() { gl_FragData[0] = entityColor; }", "", PackTranslator.Mode.ENTITY, java.util.List.of(), 330);
        assertTrue(program.vertex().contains("amethystEntityColorOut = amethystEntityColor;"));
        assertTrue(program.fragment().contains("flat in vec4 amethystEntityColor;"));
        assertFalse(PackTranslator.translate("void main() { gl_Position = ftransform(); }",
            "uniform vec4 entityColor;\nvoid main() { gl_FragData[0] = entityColor; }", "", PackTranslator.Mode.TERRAIN, java.util.List.of(), 330)
            .fragment().contains("amethystEntityColor"));
    }
}
