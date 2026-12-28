package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import dev.voidclient.amethyst.PackTranslator.Mode;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LodTextureTest {
    @Test void translucentMipColorsStayStraightThroughTheDhWaterShader() {
        int water = 0x40306090;
        assertEquals(water, LodModels.shrink(new int[]{water, water, water, water}, 2)[0]);
        assertEquals(0x10306090, LodModels.shrink(new int[]{water, 0, 0, 0}, 2)[0]);
        var program = PackTranslator.translate(
            "varying vec4 tint; void main(){ tint = gl_Color; gl_Position = ftransform(); }",
            "varying vec4 tint; void main(){ gl_FragColor = tint; }",
            "", Mode.DH_WATER, List.of(), 330);
        assertTrue(program.vertex().contains("amethystDhColor()"));
        assertFalse(program.vertex().contains("color /= max(average.a"));
    }

    @Test void denseLeavesKeepTheirFrontPixelsAndUseTheSameTextureForShadedGaps() {
        int[] tile = new int[LodModels.TILE * LodModels.TILE];
        for (int i = 0; i < tile.length; i += 2) tile[i] = 0xff70ba32;
        LodModels.backLeaves(tile);
        for (int i = 0; i < tile.length; i++) {
            assertEquals((i & 1) == 0 ? 0xff70ba32 : Colors.shade(0xff70ba32, 145), tile[i]);
        }
    }

    @Test void textureBudgetTracksThePresetWithoutChangingMeshFormat() {
        for (int level = 0; level < 5; level++) {
            assertFalse(VoxelLod.textured(level, 0));
            assertEquals(level == 0, VoxelLod.textured(level, 1));
            assertEquals(level < 2, VoxelLod.textured(level, 2));
        }
    }

    @Test void transfersTextureDetailBeforeThePackLightsTheSurface() {
        for (String type : List.of("vec3", "vec4")) {
            String swizzle = type.equals("vec3") ? ".rgb" : "";
            String varying = "varying " + type + " treeColor;\n";
            var program = PackTranslator.translate(
                varying + "void main(){ treeColor = gl_Color" + swizzle + "; gl_Position = ftransform(); }",
                varying + "void main(){ gl_FragColor = vec4(treeColor.rgb * 0.6, 1.0); }",
                "", Mode.DH_TERRAIN, List.of(), 330);
            assertTrue(program.vertex().contains("    amethystHandOnFace();"));
            var fragment = program.fragment();
            // The face is read back before anything needs what is on it.
            int read = fragment.indexOf("    amethystReadFace();");
            assertTrue(read > 0 && read < fragment.indexOf(" *= amethystSurfaceDetail();"));
            assertTrue(fragment.contains("in " + type + " amethystLodInput;"));
            assertTrue(fragment.contains("texelFetch(amethystDistantAtlas, pixel, mip)"));
            int detail = fragment.indexOf("treeColor.rgb *= amethystSurfaceDetail();");
            assertTrue(detail > 0 && detail < fragment.lastIndexOf("amethystPackMain();"));
        }
    }

    @Test void wrapsOrdinaryTerrainAlbedoAndLeavesWaterAndCustomColorsAlone() {
        String vertex = "void main(){ gl_Position = ftransform(); }";
        String fragment = "uniform sampler2D gtexture;\nvoid main(){ gl_FragColor = texture2D(gtexture, vec2(0.5)); }";
        var lod = PackTranslator.translate(vertex, fragment, "", Mode.LOD, List.of(), 330);
        assertTrue(lod.fragment().contains("amethystLodAlbedo(gtexture, vec2(0.5))"));
        assertTrue(lod.fragment().contains("amethystTextureMat[1][0] == 0.0"));
        for (Mode mode : List.of(Mode.LOD_WATER, Mode.DH_WATER, Mode.DH_TERRAIN, Mode.TERRAIN)) {
            var other = PackTranslator.translate(vertex, fragment, "", mode, List.of(), 330);
            assertFalse(other.vertex().contains("amethystLodUV"));
            assertFalse(other.fragment().contains("amethystSurfaceSample"));
        }
    }

    private static String near(String text, String path) throws IOException {
        return PackPreprocessor.process(text, path, name -> null, Map.of("DISTANT_HORIZONS", "", "FADING", "1"))
            .text();
    }

    @Test void realChunksDoNotFadeOutAtTheRenderDistance() throws IOException {
        String path = "/world0/gbuffers_water.fsh";
        // Lines that must stay as they are, then Complementary's, Eclipse's and MakeUp's fades.
        String kept = "#ifdef DISTANT_HORIZONS\nsnow = smoothstep(far * 0.5, far, d);\n#endif\n"
            + "fog = smoothstep(far * 0.9, far, d);\n";
        assertTrue(near(kept, path).contains("snow = smoothstep(far * 0.5, far, d);"));
        assertTrue(near(kept, path).contains("fog = smoothstep(far * 0.9, far, d);"));
        String faded = "#ifdef DISTANT_HORIZONS\na *= smoothstep(far, far * 0.9, d);\n#endif\n"
            + "#if defined DISTANT_HORIZONS && FADING > 0\nfloat f = smoothstep(0.98 * far, 1.03 * far, d);\n#endif\n"
            + "#ifndef DISTANT_HORIZONS\n#else\nfloat t = far - dhNearPlane;\n#endif\n";
        String moved = near(faded, path);
        assertTrue(moved.contains("a *= smoothstep((far * 1000.0), (far * 1000.0) * 0.9, d);"));
        assertTrue(moved.contains("f = smoothstep(0.98 * (far * 1000.0), 1.03 * (far * 1000.0), d);"));
        assertTrue(moved.contains("t = (far * 1000.0) - dhNearPlane;"));
        String share = "#if defined DISTANT_HORIZONS && defined FADING\n#define DH_BLENDING\n#endif\n#ifdef DH_BLENDING\n"
            + "float fog = max(length(p.xz), abs(p.y)) / far;\n#endif\nfloat border = max(length(p.xz), abs(p.y)) / far;\n";
        assertTrue(near(share, path).contains("fog = max(length(p.xz), abs(p.y)) / (far * 1000.0);"));
        assertTrue(near(share, path).contains("border = max(length(p.xz), abs(p.y)) / far;"));
        // Spooklementary's, in a function of its own.
        String dithered = "#ifdef DISTANT_HORIZONS\nif (id != 0 && getDHFadeFactor(playerPos) < dither) {\ndiscard;\n}\n#endif\n";
        assertTrue(near(dithered, path).contains("if (id != 0 && false) {"));
        assertTrue(near(dithered, "/world0/dh_water.fsh").contains("getDHFadeFactor(playerPos) < dither"));
        // The pack's distant and full-screen programs keep theirs.
        assertFalse(near(faded, "/world0/dh_water.fsh").contains("1000.0"));
        assertFalse(near(faded, "/composite.fsh").contains("1000.0"));
    }

    @Test void distantTerrainGetsTheFogOfTheTerrainAroundThePlayer() throws IOException {
        String fog = "float dhBlend = clamp((distanceFromCamera - dhNearPlane) / (dhFarPlane - distanceFromCamera), 0, 1);\n";
        String cursed = near("#define FOG_DISTANCE 3\n" + fog, "/world0/dh_water.fsh");
        assertTrue(cursed.contains("dhBlend = (1.0 - exp(-pow(distanceFromCamera / amethystF_far * float(FOG_DISTANCE), 2.0)"));
        assertTrue(cursed.contains(PackPreprocessor.NEAR_FOG));
        assertTrue(near(fog, "/world0/dh_water.fsh").contains(fog.strip()));
        String misplaced = "vec3 at = TransformScreenToWorldPoint(screen_point) * float(dhRenderDistance);\n";
        assertTrue(near(misplaced, "/dh_terrain.fsh").contains("vec3 at = vec3(amethystDistance() * dhFarPlane"));
        assertTrue(near("    output.rgb *= sky_light;\n", "/dh_terrain.fsh").contains("pow(clamp(lmcoord.y"));
        assertTrue(PackTranslator.fadesWater("vec4 funReflections(", "vec4 funReflections("));
        assertFalse(PackTranslator.fadesWater("vec3 waves(", "vec3 waves("));
        assertTrue(near("#define FOG_DISTANCE 3\n" + fog, "/world0/gbuffers_water.fsh").contains(fog.strip()));
    }

    @Test void distantWaterGetsTheTintAloneWherePacksColorBothTheSame() {
        String shared = "in vec4 glColor;\nvoid main(){ vec3 tinted = glColor.rgb; }";
        assertTrue(PackTranslator.sharesWaterTint(shared, shared));
        // BSL shows the vertex color of distant water itself.
        assertFalse(PackTranslator.sharesWaterTint(shared, "varying vec4 color;\nvoid main(){ vec4 albedo = color; }"));
        // Not a vertex color.
        String other = "void main(){ vec3 tinted = sky.rgb; }";
        assertFalse(PackTranslator.sharesWaterTint(other, other));
        String vertex = "out vec4 glColor;\nvoid main(){ glColor = gl_Color; gl_Position = ftransform(); }";
        String body = PackTranslator.translate(vertex, "in vec4 glColor;\nvoid main(){ gl_FragColor = glColor; }",
            "#define AMETHYST_WATER_TINT\n", Mode.DH_WATER, List.of(), 330).vertex();
        assertTrue(body.contains("#define AMETHYST_WATER_TINT"));
        assertTrue(body.contains("== uint(DH_BLOCK_WATER)) color = vec3(1.0);"));
    }

    @Test void varyingsInCommentsDoNotCount() {
        String vertex = "#version 460\n/*\nlayout(location = 6) out vec3 shadowData;\n*/\nvoid main() {\n}\n";
        String fragment = "#version 460\nlayout(location = 6) in vec3 shadowData;\nvoid main() {\n}\n";
        assertTrue(PackTranslator.link(vertex, fragment)[0].contains("layout(location = 6) out vec3 amethystUnwritten6;"));
    }

    @Test void terrainFollowsThePacksCornerShading() {
        assertEquals(0.0F, PackTranslator.occlusionLevel("const float ambientOcclusionLevel \t= 0.0;", 1.0F));
        assertEquals(0.7F, PackTranslator.occlusionLevel("    const float ambientOcclusionLevel = 0.7;", 1.0F));
        assertEquals(1.0F, PackTranslator.occlusionLevel("//const float ambientOcclusionLevel = 0.0;", 1.0F));
        assertEquals("", PackTranslator.occlusionDefines(false, 1.0F));
        String defines = PackTranslator.occlusionDefines(true, 1.0F);
        assertTrue(defines.contains("#define AMETHYST_SEPARATE_AO"));
        String vertex = "out vec4 tint;\nvoid main(){ tint = gl_Color; gl_Position = ftransform(); }";
        String fragment = "in vec4 tint;\nvoid main(){ gl_FragColor = tint; }";
        String body = PackTranslator.translate(vertex, fragment, defines, Mode.TERRAIN, List.of(), 330).vertex();
        assertTrue(body.contains("float amethystBrightness()"));
        assertTrue(body.contains("return vec4(tint, corner);"));
    }

    @Test void distantFogLosesItsColorLikeTheNearFog() throws IOException {
        String fog = "vec3 fog_color = fogColor;\n";
        assertTrue(near("#define FOG_DISTANCE 3\n" + fog, "/world0/dh_terrain.fsh").contains("/ 3.0), fog_color, 0.35);"));
        assertFalse(near("#define FOG_DISTANCE 3\n" + fog, "/world0/composite1.fsh").contains("0.35"));
        assertFalse(near(fog, "/world0/dh_terrain.fsh").contains("0.35"));
    }

    @Test void waterThatIgnoresDistantTerrainGetsItsFloor() {
        assertTrue(PackTranslator.missesDistantFloor("uniform sampler2D depthtex1; // dhDepthTex\nuniform sampler2D dhDepthTex1;"));
        assertFalse(PackTranslator.missesDistantFloor("uniform sampler2D depthtex1; float z = texture2D(dhDepthTex, uv).x;"));
        assertFalse(PackTranslator.missesDistantFloor("void main(){}"));
        assertTrue(PackTranslator.fadesWater("vec3 water_shader(", "vec3 water_shader_dh("));
    }

    @Test void onlyRealWaterCalmsDown() {
        String vertex = "void main(){ gl_Position = ftransform(); }", fragment = "void main(){ gl_FragColor = vec4(1.0); }";
        assertTrue(PackTranslator.translate(vertex, fragment, "", Mode.WATER, List.of(), 330).vertex().contains("smoothstep(0.5, 0.75"));
        assertFalse(PackTranslator.translate(vertex, fragment, "", Mode.TERRAIN, List.of(), 330).vertex().contains("smoothstep(0.5, 0.75"));
    }

    @Test void packsLearnWhoMadeTheGraphicsCard() {
        assertEquals(Set.of("MC_GL_VENDOR_NVIDIA", "MC_GL_RENDERER_GEFORCE"),
            PackTranslator.graphicsCard("NVIDIA", "NVIDIA GeForce RTX 4090").keySet());
        assertEquals(Set.of("MC_GL_VENDOR_AMD", "MC_GL_VENDOR_ATI", "MC_GL_RENDERER_RADEON"),
            PackTranslator.graphicsCard("AMD", "AMD Radeon RX 9070").keySet());
        assertEquals(Set.of("MC_GL_VENDOR_INTEL", "MC_GL_RENDERER_INTEL"),
            PackTranslator.graphicsCard("INTEL", "Intel(R) Arc(TM) B580").keySet());
        assertEquals(Set.of("MC_GL_VENDOR_OTHER", "MC_GL_RENDERER_OTHER"),
            PackTranslator.graphicsCard(null, null).keySet());
    }

    @Test void aReturnAfterTheNearDiscardIsHeldBackWithIt() {
        String vertex = "void main(){ gl_Position = ftransform(); }";
        String fragment = "uniform float far;\nvoid main(){ if (gl_FragCoord.x > far) { discard;\n return; } "
            + "if (gl_FragCoord.y > far) discard; else gl_FragColor = vec4(1.0); }";
        var body = PackTranslator.translate(vertex, fragment, "", Mode.DH_TERRAIN, List.of(), 330).fragment()
            .replaceAll("\\s+", " ");
        assertTrue(body.contains("{ if (amethystDistantDiscards()) { discard; return; } }"));
        assertTrue(body.contains("{ if (amethystDistantDiscards()) { discard; } }"));
        assertFalse(body.contains("} } return;"));
    }
}
