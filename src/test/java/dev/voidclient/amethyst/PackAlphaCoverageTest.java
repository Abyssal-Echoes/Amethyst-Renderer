package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PackAlphaCoverageTest {
    private static String terrain(String fragment, String defines) {
        return PackTranslator.translate(null, fragment, defines, PackTranslator.Mode.TERRAIN, List.of(), 400).fragment();
    }

    @Test
    void explicitGbufferOutputDoesNotConfusePackedLightWithOpacity() {
        String fragment = terrain("""
            uniform float alphaTestRef;
            layout(location = 0) out vec4 payload;
            void main() {
                float opacity = 1.0;
                if (opacity < alphaTestRef) discard;
                payload = vec4(1.0, 0.75, 0.5, 0.0);
            }
            """, "");
        assertTrue(fragment.contains("opacity < alphaTestRef"));
        assertTrue(fragment.contains("discard;"));
        assertFalse(fragment.contains("AMETHYST_ALPHA_FAILS(payload.a)"));
    }

    @Test
    void legacyColorAndIndexedOutputStillApplyOutputCoverage() {
        for (String legacy : List.of("gl_FragColor", "gl_FragData[0]")) {
            String fragment = terrain("void main() { " + legacy + " = vec4(1.0); }", "");
            assertTrue(fragment.contains("AMETHYST_ALPHA_FAILS(amethystFragData0.a)"));
        }
        String off = terrain("void main() { gl_FragColor = vec4(1.0); }", "#define AMETHYST_ALPHA_FAILS(a) false\n");
        assertTrue(off.contains("#define AMETHYST_ALPHA_FAILS(a) false"));
    }
}
