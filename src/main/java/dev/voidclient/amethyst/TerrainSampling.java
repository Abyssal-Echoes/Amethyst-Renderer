package dev.voidclient.amethyst;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Removes redundant texture reads from the game's RGSS terrain filter.
 *
 * <p>The original shader takes eight RGSS samples and one nearest sample for every pixel, then blends
 * them. Wherever a texel covers at least one pixel the RGSS weight is exactly zero, and once two
 * texels fit in a pixel the nearest weight is exactly zero, so one side of the blend is discarded.
 */
public final class TerrainSampling {
    private static final Logger LOGGER = LoggerFactory.getLogger("Amethyst Renderer");
    private static final String INCLUDE = "texture_sampling.glsl";
    /**
     * Only the stock source is rewritten, so resource pack replacements keep working: as the game ships it, and with
     * the upscaler's texture scale added ({@code ShaderPatches}, which runs first).
     */
    private static final Set<String> STOCK_SHA256 = Set.of(
        "ffd52a2ed71dc43f83295c71ba7648e20b5b81d3ae43b8d64b027b1881c55c7b",
        "2c4753fafa4c91622d895ae751e72ddc28c495fbf18233591a31c31a19020483");
    /** The benchmark flag wins over the settings screen. */
    private static final String FORCED = System.getProperty("amethyst.terrainSampling");

    private static final String NEAREST = "sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize)";
    private static final String BLEND_FACTOR =
        "    float blendFactor = smoothstep(transitionStart, transitionEnd, maxTexelSize);\n";
    private static final String FINAL_BLEND = "    vec4 nearestColor = " + NEAREST + ";\n";
    private static final String TWO_MIP_LOOP = """
                rgssColorLow += textureLod(source, sampleUV, mipLevelLow);
                rgssColorHigh += textureLod(source, sampleUV, mipLevelHigh);
        """;
    private static final String TWO_MIP_BLEND = "    vec4 rgssColor = mix(rgssColorLow, rgssColorHigh, mipBlend);\n";

    private enum Mode {
        /** Leave the shader alone. */
        VANILLA,
        /** Skip samples with a blend weight of exactly zero. */
        EXACT,
        /** Also let the trilinear block sampler blend the two mip levels. */
        TRILINEAR,
        /** Gradually collapse the four taps when their spacing falls well below a mip texel. */
        FAST;

        static Mode parse(String name) {
            if (name != null) {
                for (var mode : values()) {
                    if (mode.name().equalsIgnoreCase(name)) {
                        return mode;
                    }
                }
                LOGGER.warn("Unknown terrain sampling mode '{}'", name);
            }
            return EXACT;
        }
    }

    private TerrainSampling() {}

    /** Whether the mode is fixed by a launch flag, so the settings screen cannot change it. */
    public static boolean forced() {
        return FORCED != null;
    }

    /** The mode for the next shader load. Changes apply when resources reload. */
    public static String mode() {
        return Mode.parse(FORCED != null ? FORCED : GraphicsProfiles.textureSampling()).name().toLowerCase(Locale.ROOT);
    }

    public static String optimize(Identifier id, String source) {
        Mode mode = Mode.parse(FORCED != null ? FORCED : GraphicsProfiles.textureSampling());
        if (mode == Mode.VANILLA || !id.getNamespace().equals("minecraft") || !id.getPath().equals(INCLUDE)
                || !TerrainBatches.isVulkan()) {
            return source;
        }
        if (!STOCK_SHA256.contains(sha256(source))) {
            LOGGER.info("Keeping the replaced {} from a resource pack", id);
            return source;
        }
        // textureLod and textureGrad have explicit derivatives, so they are valid inside these branches.
        String result = replace(source, BLEND_FACTOR,
            BLEND_FACTOR + "    if (blendFactor <= 0.0) {\n        return " + NEAREST + ";\n    }\n");
        result = replace(result, FINAL_BLEND,
            "    if (blendFactor >= 1.0) {\n        return rgssColor;\n    }\n\n" + FINAL_BLEND);
        if (mode == Mode.TRILINEAR || mode == Mode.FAST) {
            result = replace(result, TWO_MIP_LOOP,
                "        rgssColorLow += textureLod(source, sampleUV, mipLevelExact);\n");
            result = replace(result, TWO_MIP_BLEND, "    vec4 rgssColor = rgssColorLow;\n");
        }
        if (mode == Mode.FAST) {
            // At mip 2 the maximum offset is <0.1 mip texel. Fade the footprint down continuously
            // over the preceding octave and use one explicit-LOD read from here on.
            String mip = "    float mipLevelExact = max(0.0, log2(effectiveDerivative / minPixelSize));\n";
            result = replace(result, mip, mip + """
                    if (mipLevelExact >= 2.0) {
                        return textureLod(source, uv, mipLevelExact);
                    }
                    vec2 radius = pixelSize * (1.0 - smoothstep(1.0, 2.0, mipLevelExact));
                """);
            result = replace(result, "uv + offsets[i] * pixelSize", "uv + offsets[i] * radius");
        }
        if (result == null) {
            LOGGER.warn("Could not optimize {}", id);
            return source;
        }
        LOGGER.info("Optimized terrain texture sampling ({})", mode);
        return result;
    }

    private static String replace(String source, String target, String replacement) {
        if (source == null) {
            return null;
        }
        int index = source.indexOf(target);
        if (index < 0 || source.indexOf(target, index + 1) >= 0) {
            return null;
        }
        return source.substring(0, index) + replacement + source.substring(index + target.length());
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
