package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.GpuFormat;

/** The texture formats shader pack buffers get. */
final class PackFormats {
    private PackFormats() {}

    /**
     * The texture format for a buffer format a pack declares. Undeclared buffers are RGBA8 in OptiFine and Iris, and
     * packs count on the clamping that formats like RGBA8 and R11F_G11F_B10F do. Three-channel formats become
     * four-channel ones, and integer formats a float buffer, since the programs write floats; null means the default.
     */
    static GpuFormat bufferFormat(String declared) {
        if (declared == null) {
            return GpuFormat.RGBA8_UNORM;
        }
        return switch (declared) {
            case "R8" -> GpuFormat.R8_UNORM;
            case "RG8" -> GpuFormat.RG8_UNORM;
            case "RGB8", "RGBA8", "RGBA" , "RGB" -> GpuFormat.RGBA8_UNORM;
            case "R8_SNORM" -> GpuFormat.R8_SNORM;
            case "RG8_SNORM" -> GpuFormat.RG8_SNORM;
            case "RGB8_SNORM", "RGBA8_SNORM" -> GpuFormat.RGBA8_SNORM;
            case "R16" -> GpuFormat.R16_UNORM;
            case "RG16" -> GpuFormat.RG16_UNORM;
            case "RGB16", "RGBA16" -> GpuFormat.RGBA16_UNORM;
            case "R16_SNORM" -> GpuFormat.R16_SNORM;
            case "RG16_SNORM" -> GpuFormat.RG16_SNORM;
            case "RGB16_SNORM", "RGBA16_SNORM" -> GpuFormat.RGBA16_SNORM;
            case "R16F" -> GpuFormat.R16_FLOAT;
            case "RG16F" -> GpuFormat.RG16_FLOAT;
            case "RGB16F", "RGBA16F" -> GpuFormat.RGBA16_FLOAT;
            case "R32F" -> GpuFormat.R32_FLOAT;
            case "RG32F" -> GpuFormat.RG32_FLOAT;
            case "RGB32F", "RGBA32F" -> GpuFormat.RGBA32_FLOAT;
            case "R11F_G11F_B10F" -> GpuFormat.RG11B10_FLOAT;
            case "RGB10_A2" -> GpuFormat.RGB10A2_UNORM;
            default -> null;
        };
    }
}
