package dev.voidclient.amethyst;

import java.util.Map;
import java.util.regex.Pattern;

/** Transfer the surface atlas to nearby opaque shader-pack faces without modifying any pack files. */
final class LodTexture {
    private static final Pattern COLOR = Pattern.compile("\\b(\\w+)\\s*=\\s*gl_Color(?:\\.(?:rgb|rgba|xyz|xyzw))?\\s*;");
    static final Pattern ALBEDO = Pattern.compile("\\b(?:texture2D|texture)\\s*\\(\\s*(gtexture|tex)\\s*,");

    // Only adapt a direct vertex color handoff. Packs that build custom materials keep their own path.
    static String colorInput(String vertex, Map<String, String> outputs, Map<String, String> inputs) {
        var matcher = COLOR.matcher(vertex);
        while (matcher.find()) {
            String name = matcher.group(1), type = outputs.get(name);
            if (("vec4".equals(type) || "vec3".equals(type)) && type.equals(inputs.get(name))) return name;
        }
        return null;
    }

    // The local coordinates remain unwrapped across a merged rectangle, including across chunk boundaries.
    static final String VERTEX = """
        layout(location = 42) out vec3 amethystLodUV;
        vec3 amethystLodCoordinates() {
            if (amethystTextureMat[1][0] == 0.0) return vec3(0.0);
            vec3 p = (amethystLodPosition() - amethystModelOffset) / amethystTextureMat[0][0];
            uint f = amethystLodFace();
            vec2 uv = f < 2u ? p.xz : vec2(f < 4u ? p.x : p.z, -p.y);
            return vec3(uv, float(Quad.z & 16383u));
        }
        """;

    /**
     * Leaves and plants in the distance are see-through in places. The pack's program is the only one that draws them,
     * so it leaves those out itself, whatever texture the pack reads. The tile's number is negative for other faces.
     */
    static final String CUTOUT_VERTEX = """
        layout(location = 44) out vec3 amethystLodCutout;
        vec3 amethystCutoutOf() {
            if (((Quad.x >> 30) & 1u) == 0u) return vec3(0.0, 0.0, -1.0);
            bool shape = (Quad.y >> 31) != 0u;
            vec3 p = (amethystLodPosition() - amethystModelOffset) / (shape ? 4.0 : amethystTextureMat[0][0]);
            uint f = shape ? 1u : amethystLodFace();
            return vec3(f < 2u ? p.xz : vec2(f < 4u ? p.x : p.z, -p.y), float(Quad.z & 16383u));
        }
        """;
    static final String CUTOUT_FRAGMENT = """
        layout(location = 44) in vec3 amethystLodCutout;
        void amethystCutout() {
            vec2 dx = dFdx(amethystLodCutout.xy), dy = dFdy(amethystLodCutout.xy);
            if (amethystLodCutout.z < -0.5) return;
            float footprint = max(dot(dx, dx), dot(dy, dy)) * mix(256.0, 100.0, amethystTextureMat[1][0]);
            int mip = int(clamp(0.5 * log2(max(footprint, 1.0)) + 0.5, 0.0, 4.0));
            int size = 16 >> mip, id = int(amethystLodCutout.z + 0.5);
            ivec2 pixel = ivec2(id & 127, id >> 7) * size + ivec2(fract(amethystLodCutout.xy) * float(size));
            if (texelFetch(amethystDistantAtlas, pixel, mip).a < 0.5) discard;
        }
        """;

    // Match the native nearest-mip sampler. Integer addressing prevents bleeding from neighboring tiles.
    static final String FRAGMENT = """
        layout(location = 42) in vec3 amethystLodUV;
        ivec2 amethystLodTile() {
            int id = int(amethystLodUV.z + 0.5);
            return ivec2(id & 127, id >> 7);
        }
        vec4 amethystSurfaceSample() {
            vec2 p = amethystLodUV.xy;
            vec2 dx = dFdx(p), dy = dFdy(p);
            float footprint = max(dot(dx, dx), dot(dy, dy)) * 100.0;
            int mip = int(clamp(0.5 * log2(max(footprint, 1.0)) + 0.5, 0.0, 4.0));
            int size = 16 >> mip;
            ivec2 pixel = amethystLodTile() * size + ivec2(fract(p) * float(size));
            return texelFetch(amethystDistantAtlas, pixel, mip);
        }
        """;

    static final String DH = """
        vec3 amethystSurfaceDetail() {
            if (amethystTextureMat[1][0] == 0.0) return vec3(1.0);
            vec4 texel = amethystSurfaceSample();
            if (texel.a < 0.5) discard;
            vec3 mean = texelFetch(amethystDistantAtlas, amethystLodTile(), 4).rgb;
            // Keep the pack's biome tint, seasonal changes and lighting. Restore only texture contrast.
            return clamp(texel.rgb / max(mean, vec3(0.02)), vec3(0.0), vec3(2.5));
        }
        """;

    static final String TERRAIN = """
        vec4 amethystLodAlbedo(sampler2D atlas, vec2 uv) {
            if (amethystTextureMat[1][0] == 0.0) return texture(atlas, uv);
            return amethystSurfaceSample();
        }
        vec4 amethystLodAlbedo(sampler2D atlas, vec2 uv, float bias) {
            if (amethystTextureMat[1][0] == 0.0) return texture(atlas, uv, bias);
            return amethystSurfaceSample();
        }
        """;

    private LodTexture() {}
}
