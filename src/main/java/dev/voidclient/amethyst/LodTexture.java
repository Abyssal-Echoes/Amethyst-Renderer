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

    /**
     * What the pixels of a solid distant face need besides the pack's own values: which face it is, and where on it they
     * lie, unwrapped across a merged rectangle. There are millions of these faces, and each number handed on for every
     * corner costs more than reading the face again.
     */
    static final String VERTEX = """
        layout(location = 42) flat out uint amethystFace;
        layout(location = 44) out vec2 amethystOnFace;
        void amethystHandOnFace() {
        #ifdef AMETHYST_FAR
            amethystFace = 0u;
            amethystOnFace = vec2(0.0);
        #else
            // The top bit marks leaves and plants, so the depth alone needs to read no other face again.
            amethystFace = uint(gl_VertexIndex >> 2) | ((Quad.x << 1) & 0x80000000u);
            vec3 p = (amethystLodPosition() - amethystModelOffset) / amethystTextureMat[0][0];
            uint f = (Quad.y >> 31) != 0u ? 1u : amethystLodFace();
            amethystOnFace = f < 2u ? p.xz : vec2(f < 4u ? p.x : p.z, -p.y);
        #endif
        }
        """;

    /** Reads them back, and leaves out the see-through places of leaves and plants, whatever texture the pack reads. */
    static final String FACE = """
        layout(location = 42) flat in uint amethystFace;
        layout(location = 44) in vec2 amethystOnFace;
        #ifndef AMETHYST_FAR
        uniform usamplerBuffer AmethystFaces;
        #endif
        """ + HorizonPipeline.SHARED_EDGE + """
        uvec4 amethystQuad = uvec4(0u);
        vec2 amethystCell = vec2(0.0);
        // Distant tiles further out have no texture of their own; TextureMat[1][0] says so.
        vec3 amethystLodUV = vec3(0.0);
        void amethystReadFace() {
        #ifndef AMETHYST_FAR
        #ifdef AMETHYST_DEPTH_ONLY
            if ((amethystFace >> 31) == 0u && amethystTextureMat[3] == vec4(0.0)) return;
        #endif
            amethystQuad = texelFetch(AmethystFaces, int(amethystFace & 0x7FFFFFFFu));
            uint f = (amethystQuad.x >> 23) & 7u;
            bool shape = (amethystQuad.y >> 31) != 0u;
            float scale = amethystTextureMat[0][0];
            if (amethystTextureMat[1][0] != 0.0) amethystLodUV = vec3(amethystOnFace, float(amethystQuad.z & 16383u));
            vec2 place = amethystOnFace * scale;
            if (!shape && f >= 2u) {
                vec2 at = vec2(float(amethystQuad.x & 127u), float((amethystQuad.x >> 16) & 127u)) + (f == 3u ? vec2(0.0, 1.0)
                    : f == 5u ? vec2(1.0, 0.0) : vec2(0.0));
                float inset = float((amethystQuad.x >> 26) & 15u) / 16.0;
                place = f < 4u ? vec2(place.x, at.y * scale + (f == 2u ? inset : -inset))
                    : vec2(at.x * scale + (f == 4u ? inset : -inset), place.x);
            }
            amethystCell = amethystCellOf(amethystQuad, place);
        #endif
        }
        void amethystCutout() {
            bool shape = (amethystQuad.y >> 31) != 0u;
            vec2 on = shape ? amethystOnFace * amethystTextureMat[0][0] / 4.0 : amethystOnFace;
            vec2 dx = dFdx(on), dy = dFdy(on);
            if (((amethystQuad.x >> 30) & 1u) == 0u) return;
            float footprint = max(dot(dx, dx), dot(dy, dy)) * mix(256.0, 100.0, amethystTextureMat[1][0]);
            int mip = int(clamp(0.5 * log2(max(footprint, 1.0)) + 0.5, 0.0, 4.0));
            int size = 16 >> mip, id = int(amethystQuad.z & 16383u);
            ivec2 pixel = ivec2(id & 127, id >> 7) * size + ivec2(fract(on) * float(size));
            if (texelFetch(amethystDistantAtlas, pixel, mip).a < 0.5) discard;
        }
        """;

    // Match the native nearest-mip sampler. Integer addressing prevents bleeding from neighboring tiles.
    static final String FRAGMENT = """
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
