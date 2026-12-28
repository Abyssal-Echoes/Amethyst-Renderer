package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.renderpearl.api.GpuFormat;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The entity, hand, weather and cloud pieces of shader pack support that need no game. */
class PackProgramsTest {
    @Test
    void waterUsesOnlyAbsentProgramsAsFallbacks() throws IOException {
        String fragment = "void main() { gl_FragColor = vec4(1.0); }";
        var files = new HashMap<String, String>();
        files.put("/gbuffers_basic.fsh", fragment);
        files.put("/dh_terrain.fsh", fragment);
        var pack = ShaderPack.read("Basic", files::get, "minecraft:overworld", Map.of());
        assertEquals("gbuffers_basic", pack.waterStage().name());
        assertEquals("dh_terrain", pack.distantWaterStage().name());
        pack.switchedOff.add("gbuffers_water");
        pack.disabled.add("dh_water");
        assertNull(pack.waterStage());
        assertNull(pack.distantWaterStage());

        files.put("/gbuffers_water.fsh", fragment);
        files.put("/dh_water.fsh", fragment);
        var dedicated = ShaderPack.read("Water", files::get, "minecraft:overworld", Map.of());
        assertEquals("gbuffers_water", dedicated.waterStage().name());
        assertEquals("dh_water", dedicated.distantWaterStage().name());
    }

    @Test
    void entityPipelinesGoToTheRightProgram() {
        assertEquals(EntityDraws.Kind.OPAQUE, EntityDraws.kind("pipeline/entity_cutout"));
        assertEquals(EntityDraws.Kind.OPAQUE, EntityDraws.kind("pipeline/item_cutout"));
        assertEquals(EntityDraws.Kind.OPAQUE, EntityDraws.kind("pipeline/armor_cutout_no_cull"));
        assertEquals(EntityDraws.Kind.TRANSLUCENT, EntityDraws.kind("pipeline/entity_translucent"));
        assertEquals(EntityDraws.Kind.TRANSLUCENT, EntityDraws.kind("pipeline/item_translucent"));
        // Enchanted armor and tridents, which the game draws together with their glint.
        assertEquals(EntityDraws.Kind.OPAQUE, EntityDraws.kind("pipeline/armor_cutout_no_cull_glint"));
        assertEquals(EntityDraws.Kind.OPAQUE, EntityDraws.kind("pipeline/entity_solid_glint"));
        assertEquals(EntityDraws.Kind.OPAQUE, EntityDraws.kind("pipeline/item_cutout_glint"));
        // See-through glint, shadows and dissolving keep the game's look; so does everything that is not an entity.
        assertNull(EntityDraws.kind("pipeline/entity_shadow"));
        assertNull(EntityDraws.kind("pipeline/item_translucent_glint"));
        assertNull(EntityDraws.kind("pipeline/entity_cutout_dissolve"));
        assertNull(EntityDraws.kind("pipeline/solid_terrain"));
        assertNull(EntityDraws.kind("pipeline/text"));
        assertNull(EntityDraws.kind("core/entity"));
    }

    @Test
    void declaredFormatsClampLikeOpenGl() {
        // Undeclared buffers are RGBA8 in OptiFine and Iris.
        assertEquals(GpuFormat.RGBA8_UNORM, PackFormats.bufferFormat(null));
        assertEquals(GpuFormat.RG11B10_FLOAT, PackFormats.bufferFormat("R11F_G11F_B10F"));
        assertEquals(GpuFormat.RGBA8_UNORM, PackFormats.bufferFormat("RGB8"));
        assertEquals(GpuFormat.RGBA16_UNORM, PackFormats.bufferFormat("RGBA16"));
        assertEquals(GpuFormat.RGBA16_FLOAT, PackFormats.bufferFormat("RGB16F"));
        assertEquals(GpuFormat.R8_UNORM, PackFormats.bufferFormat("R8"));
        assertEquals(GpuFormat.RGB10A2_UNORM, PackFormats.bufferFormat("RGB10_A2"));
        // Integer formats are left to the float default, since pack programs write floats.
        assertNull(PackFormats.bufferFormat("R32UI"));
    }

    @Test
    void cloudProgramsThatDrawNothingHideTheGamesClouds() {
        assertTrue(ShaderPack.alwaysDiscards("uniform sampler2D tex;\nvoid main() {\n    discard;\n}\n"));
        assertTrue(ShaderPack.alwaysDiscards("void main(void){discard;}"));
        assertFalse(ShaderPack.alwaysDiscards("void main() {\n    vec4 color = texture2D(tex, uv);\n"
            + "    if (color.a < 0.1) discard;\n    gl_FragData[0] = color;\n}\n"));
        assertFalse(ShaderPack.alwaysDiscards(null));
    }

    @org.junit.jupiter.api.Test
    void packsFindTheFeaturesTheyAskFor() {
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of("IRIS_FEATURE_CUSTOM_IMAGES", "IRIS_FEATURE_SSBO"),
            ShaderPack.features("a = b\n  iris.features.optional = CUSTOM_IMAGES \\\n SSBO FADE_VARIABLE\nc = SSBO\n").keySet());
        org.junit.jupiter.api.Assertions.assertTrue(ShaderPack.features("#iris.features.optional = SSBO\n").isEmpty());
    }

    /** Only programs that surely leave vertices in place may have their depth drawn by a program of Amethyst's own. */
    @Test
    void knowsProgramsThatKeepVerticesInPlace() {
        String plain = "vec4 position = gbufferModelViewInverse * gl_ModelViewMatrix * gl_Vertex;\n";
        assertTrue(keeps("gl_Position = ftransform();"));
        assertTrue(keeps(plain + "float height = position.y + cameraPosition.y;\n"
            + "gl_Position = dhProjection * gbufferModelView * position; gl_Position.xy = TAAJitter(gl_Position.xy, gl_Position.w);"));
        assertFalse(keeps(plain + "position.y -= curve(position.xz); gl_Position = dhProjection * gbufferModelView * position;"));
        assertFalse(keeps(plain + "position.y -= 0.125; gl_Position = dhProjection * gbufferModelView * position;"));
        assertFalse(keeps("vec3 p = gl_Vertex.xyz; p = floor(p + 0.5); gl_Position = dhProjection * gbufferModelView * vec4(p, 1.0);"));
        assertFalse(keeps("vec4 bent = bend(gl_Vertex); gl_Position = gl_ProjectionMatrix * gl_ModelViewMatrix * bent;"));
    }

    private static boolean keeps(String main) {
        var program = PackTranslator.translate("uniform mat4 gbufferModelView, gbufferModelViewInverse, dhProjection;\n"
            + "uniform vec3 cameraPosition;\nvec2 TAAJitter(vec2 at, float w) { return at; }\nfloat curve(vec2 at) { return at.x; }\n"
            + "vec4 bend(vec4 at) { return at; }\nvoid main() {\n" + main + "\n}\n", "void main() { gl_FragData[0] = vec4(1.0); }\n", "",
            PackTranslator.Mode.DH_TERRAIN, java.util.List.of(), 120);
        return PackTranslator.keepsPlaces(program.vertex());
    }

    /** The depth of a program leaves out the same pixels and writes no color. */
    @Test
    void drawsOnlyTheDepth() {
        var program = PackTranslator.translate("varying vec2 uv;\nvoid main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }\n",
            "varying vec2 uv;\nuniform sampler2D texture;\nvoid main() { vec4 color = texture2D(texture, uv); if (color.a < 0.3) discard;"
            + " /* DRAWBUFFERS:02 */ gl_FragData[0] = color; gl_FragData[1] = vec4(1.0); }\n", "", PackTranslator.Mode.TERRAIN,
            java.util.List.of(), 120);
        var depth = PackTranslator.depthOnly(program, false);
        assertTrue(depth.fragment().contains("discard"));
        assertFalse(java.util.regex.Pattern.compile("\\)\\s*out\\s").matcher(depth.fragment()).find());
        assertTrue(depth.vertex().contains("invariant gl_Position;"));
        assertTrue(PackTranslator.invariant(program).vertex().contains("invariant gl_Position;"));
    }
}
