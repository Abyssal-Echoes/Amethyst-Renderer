package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PackOptionsTest {
    private static final String SETTINGS = """
        #define SHADOWS // Draws shadows
        //#define BLOOM
        #define FOG_DENSITY 1.0 // How thick fog is [0.5 1.0 2.0]
        #define INCLUDE_GUARD
        const int shadowMapResolution = 2048; // [1024 2048 4096]
        const bool shadowHardwareFiltering = true;
        #define NOT_TESTED
        """;
    private static final String PROGRAM = """
        #ifdef SHADOWS
        #endif
        #if defined BLOOM && defined(INCLUDE_GUARD)
        #endif
        """;

    private static PackOptions options() {
        return PackOptions.discover(Map.of("/lib/settings.glsl", SETTINGS, "/final.fsh", PROGRAM));
    }

    @Test
    void settingsIncludeEnablesCompositePass() throws IOException {
        var files = Map.of(
            "/shaders.settings", "#define TAA\n",
            "/shaders.properties", "program.composite.enabled=TAA\n",
            "/composite.fsh", "#include \"shaders.settings\"\n#ifdef TAA\nvoid main() { gl_FragColor = vec4(1); }\n#endif\n",
            "/composite.vsh", "void main() { gl_Position = ftransform(); }\n",
            "/final.fsh", "void main() { gl_FragColor = vec4(1); }\n");
        var pack = ShaderPack.read("Settings", new ShaderPack.Source() {
            public String read(String path) { return files.get(path); }
            public List<String> files() { return List.copyOf(files.keySet()); }
        }, "minecraft:overworld", Map.of());
        assertEquals("true", pack.options.value("TAA"));
        assertTrue(pack.stages.stream().anyMatch(stage -> stage.name().equals("composite")));
    }

    @Test
    void ignoresValuesThePackDoesNotList() {
        var options = options();
        // Saved by an older pack version: not in the list, so the pack's own value stays, as in Iris.
        options.set("FOG_DENSITY", "1.80");
        assertEquals("1.0", options.value("FOG_DENSITY"));
        options.set("FOG_DENSITY", "2");
        assertEquals("2", options.value("FOG_DENSITY"));
        options.set("SHADOWS", "maybe");
        assertEquals("true", options.value("SHADOWS"));
        options.set("shadowMapResolution", "4096");
        assertEquals("4096", options.value("shadowMapResolution"));
    }

    @Test
    void findsOptionsLikeOptiFine() {
        var options = options().options();
        assertEquals(PackOptions.Kind.BOOLEAN, options.get("SHADOWS").kind());
        assertEquals("true", options.get("SHADOWS").value());
        assertEquals("Draws shadows", options.get("SHADOWS").comment());
        assertEquals("false", options.get("BLOOM").value());
        assertEquals(List.of("0.5", "1.0", "2.0"), options.get("FOG_DENSITY").values());
        assertEquals("2048", options.get("shadowMapResolution").value());
        assertTrue(options.get("shadowHardwareFiltering").isBoolean());
        // A define nothing tests is not an option.
        assertNull(options.get("NOT_TESTED"));
    }

    @Test
    void rewritesDeclarations() {
        var options = options();
        options.set("SHADOWS", "false");
        options.set("BLOOM", "true");
        options.set("FOG_DENSITY", "2.0");
        options.set("shadowMapResolution", "4096");
        String text = options.apply(SETTINGS);
        assertTrue(text.contains("//#define SHADOWS // Draws shadows"), text);
        assertTrue(text.contains("\n#define BLOOM"), text);
        assertTrue(text.contains("#define FOG_DENSITY 2.0 // How thick"), text);
        assertTrue(text.contains("shadowMapResolution = 4096;"), text);
        // Choosing the pack's own value removes the choice.
        options.set("FOG_DENSITY", "1.0");
        assertFalse(options.chosen().containsKey("FOG_DENSITY"));
    }

    @Test
    void evaluatesProgramConditions() {
        var options = options();
        options.set("BLOOM", "true");
        var properties = PackProperties.parse("""
            program.world0/composite2.enabled = BLOOM && !SHADOWS
            program.composite3.enabled = SHADOWS
            program.composite4.enabled = FOG_DENSITY > 1.5
            """);
        var macros = options.macros();
        assertFalse(properties.programEnabled("world0", "composite2", macros));
        assertTrue(properties.programEnabled("world0", "composite3", macros));
        assertTrue(properties.programEnabled("", "composite1", macros));
        assertFalse(properties.programEnabled("", "composite4", macros));
        options.set("FOG_DENSITY", "2.0");
        assertTrue(properties.programEnabled("", "composite4", options.macros()));
    }

    @Test
    void readsTextureDirectives() {
        var properties = PackProperties.parse("""
            texture.noise = tex/noise.png
            texture.deferred.depthtex0 = image/scatter.dat TEXTURE_3D RGB16F 32 64 32 RGB HALF_FLOAT
            customTexture.moon = texture/moon.png
            size.buffer.colortex4 = 256 256
            flip.composite5.colortex7 = true
            """);
        assertEquals("tex/noise.png", properties.noise.path());
        var spec = properties.stageTextures.get("deferred").get("depthtex0");
        assertTrue(spec.is3d());
        assertEquals(64, spec.height());
        assertEquals(32, spec.depth());
        assertEquals("HALF_FLOAT", spec.pixelType());
        assertEquals("texture/moon.png", properties.customTextures.get("moon").path());
        assertEquals(256.0F, properties.bufferSizes.get(4)[0]);
        assertTrue(properties.flips.get("composite5.colortex7"));
    }

    @Test
    void continuationStopsAtConditional() throws Exception {
        String text = "#ifdef ON\nuniform.float.x = if( \\\n\tmoonPhase == 0, 1.0, \\\n\t0.5 \\\n) \\\n#else\nuniform.float.x = 1.0\n#endif\n";
        String out = PackPreprocessor.process(text, "/shaders.properties", path -> null, Map.of("ON", "")).text();
        var customs = new ArrayList<String>();
        var parsed = PackTranslator.customUniforms(out, customs);
        assertTrue(customs.isEmpty(), "failed: " + customs);
        assertEquals(1, parsed.size());
        assertTrue(out.contains("0.5"));
        assertFalse(out.contains("= 1.0\n"), out);
    }

    @Test
    void foldsPassThroughGeometry() {
        String vertex = "#version 330 compatibility\nout vec2 v_uv;\nvoid main() { v_uv = vec2(1.0); gl_Position = vec4(0.0); }\n";
        String geometry = """
            layout(triangles) in;
            layout(triangle_strip, max_vertices = 3) out;
            in vec2 v_uv[];
            out vec2 uv;
            flat out float textureResolution;
            void main() {
                textureResolution = 1.0;
                for (int i = 0; i < 3; i++) {
                    gl_Position = gl_in[i].gl_Position;
                    uv = v_uv[i];
                    EmitVertex();
                }
                EndPrimitive();
            }
            """;
        String folded = ShaderPack.foldGeometry(vertex, geometry);
        assertTrue(folded.contains("uv = v_uv;"), folded);
        assertTrue(folded.contains("flat out float textureResolution;"), folded);
        assertTrue(folded.contains("textureResolution = float(16);"), folded);
        assertTrue(folded.indexOf("out vec2 uv;") > folded.indexOf("#version"), folded);
        assertNull(ShaderPack.foldGeometry(vertex, geometry.replace("max_vertices = 3", "max_vertices = 6")));
    }
}
