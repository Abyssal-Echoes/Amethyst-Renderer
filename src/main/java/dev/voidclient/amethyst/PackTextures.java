package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.slf4j.LoggerFactory;

/**
 * The textures a shader pack binds itself, from {@code texture.*}, {@code customTexture.*} and
 * {@code texture.noise}: images from the pack, raw data with the layout the pack gives, and the game's own
 * textures by resource name. Raw 3D data becomes a tiled 2D image, since the game's Vulkan backend only makes 2D
 * textures; {@link PackTranslator} turns 3D lookups into reads of the right tiles.
 */
final class PackTextures implements AutoCloseable {
    /** A texture ready to bind, with the layout macro value of a 3D texture, or null for a 2D one. */
    record Bound(GpuTextureView view, GpuSampler sampler, String layout) {
        boolean is3d() {
            return layout != null;
        }
    }

    private static final Pattern BLUR = Pattern.compile("\"blur\"\\s*:\\s*(true|false)");
    private static final Pattern CLAMP = Pattern.compile("\"clamp\"\\s*:\\s*(true|false)");
    /** Bytes written to the GPU at once, so the game's upload memory is not asked for a whole volume. */
    private static final int STRIP_BYTES = 2 << 20;

    private final Map<PackProperties.TextureSpec, Bound> loaded = new HashMap<>();
    private final List<GpuTexture> textures = new ArrayList<>();
    private final List<GpuTextureView> views = new ArrayList<>();
    private final Map<String, byte[]> files;
    private final String pack;

    PackTextures(String pack, Map<String, byte[]> files) {
        this.pack = pack;
        this.files = files;
    }

    /** The texture for a spec, loaded once; null when the pack does not have the file or it cannot be read. */
    Bound get(PackProperties.TextureSpec spec) {
        if (spec == null) {
            return null;
        }
        if (loaded.containsKey(spec)) {
            return loaded.get(spec);
        }
        Bound bound = null;
        try {
            bound = load(spec);
        } catch (IOException | RuntimeException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} texture {} could not be loaded: {}", pack,
                spec.path(), exception.toString());
        }
        loaded.put(spec, bound);
        return bound;
    }

    private Bound load(PackProperties.TextureSpec spec) throws IOException {
        String path = spec.path();
        if (path.contains(":")) {
            // The game's own texture, such as minecraft:textures/environment/clouds.png.
            var texture = Minecraft.getInstance().getTextureManager().getTexture(Identifier.parse(path));
            return new Bound(texture.getTextureView(), RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST), null);
        }
        byte[] data = files.get(path);
        if (data == null) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Shader pack {} has no texture file {}", pack, path);
            return null;
        }
        // As in Iris, raw data is filtered linearly unless its .mcmeta says otherwise; images are not.
        boolean blur = spec.blur() || spec.raw();
        boolean clamp = spec.clamp();
        byte[] meta = files.get(path + ".mcmeta");
        if (meta != null) {
            String text = new String(meta, StandardCharsets.UTF_8);
            var blurred = BLUR.matcher(text);
            if (blurred.find()) {
                blur = blurred.group(1).equals("true");
            }
            var clamped = CLAMP.matcher(text);
            if (clamped.find()) {
                clamp = clamped.group(1).equals("true");
            }
        }
        if (!spec.raw()) {
            return image(path, data, blur, clamp);
        }
        return raw(spec, data, blur, clamp);
    }

    private Bound image(String path, byte[] data, boolean blur, boolean clamp) throws IOException {
        try (var read = NativeImage.read(data)) {
            NativeImage image = read;
            NativeImage converted = null;
            if (read.format() != NativeImage.Format.RGBA) {
                converted = new NativeImage(read.getWidth(), read.getHeight(), false);
                for (int y = 0; y < read.getHeight(); y++) {
                    for (int x = 0; x < read.getWidth(); x++) {
                        converted.setPixel(x, y, read.getPixel(x, y));
                    }
                }
                image = converted;
            }
            try {
                var device = RenderSystem.getDevice();
                var texture = device.createTexture(() -> "Amethyst pack texture " + path, GpuTexture.USAGE_TEXTURE_BINDING
                    | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, image.getWidth(), image.getHeight(), 1, 1);
                textures.add(texture);
                var view = device.createTextureView(texture);
                views.add(view);
                device.createCommandEncoder().writeToTexture(texture, image);
                return new Bound(view, sampler(blur, clamp), null);
            } finally {
                if (converted != null) {
                    converted.close();
                }
            }
        }
    }

    private static GpuSampler sampler(boolean blur, boolean clamp) {
        var filter = blur ? FilterMode.LINEAR : FilterMode.NEAREST;
        return clamp ? RenderSystem.getSamplerCache().getClampToEdge(filter)
            : RenderSystem.getSamplerCache().getRepeat(filter);
    }

    /** Raw data in the layout the pack gives, such as {@code RGB16F 32 64 32 RGB HALF_FLOAT}. */
    private Bound raw(PackProperties.TextureSpec spec, byte[] data, boolean blur, boolean clamp) {
        int channels = channels(spec.pixelFormat());
        int size = elementSize(spec.pixelType());
        if (channels == 0 || size == 0) {
            throw new IllegalArgumentException("unsupported pixel layout " + spec.pixelFormat() + " " + spec.pixelType());
        }
        var target = targetFormat(spec.internalFormat(), channels);
        if (target == null) {
            throw new IllegalArgumentException("unsupported format " + spec.internalFormat());
        }
        int width = Math.max(1, spec.width());
        int height = Math.max(1, spec.height());
        int depth = spec.is3d() ? Math.max(1, spec.depth()) : 1;
        long needed = (long) width * height * depth * channels * size;
        if (data.length < needed) {
            throw new IllegalArgumentException("the file has " + data.length + " bytes, the layout needs " + needed);
        }
        var source = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        boolean bgr = spec.pixelFormat().startsWith("BGR");
        int outChannels = target.channels;
        int texel = outChannels * target.bytes;
        int imageWidth;
        int imageHeight;
        int columns = 1;
        if (depth > 1) {
            int tileWidth = width + 2;
            int tileHeight = height + 2;
            columns = Math.clamp((int) Math.ceil(Math.sqrt(depth * (double) tileHeight / tileWidth)), 1, depth);
            imageWidth = columns * tileWidth;
            imageHeight = (depth + columns - 1) / columns * tileHeight;
        } else {
            imageWidth = width;
            imageHeight = height;
        }
        var out = ByteBuffer.allocateDirect(imageWidth * imageHeight * texel).order(ByteOrder.LITTLE_ENDIAN);
        float[] value = new float[4];
        for (int z = 0; z < depth; z++) {
            int originX = depth > 1 ? (z % columns) * (width + 2) + 1 : 0;
            int originY = depth > 1 ? (z / columns) * (height + 2) + 1 : 0;
            int first = depth > 1 ? -1 : 0;
            int lastX = depth > 1 ? width : width - 1;
            int lastY = depth > 1 ? height : height - 1;
            for (int y = first; y <= lastY; y++) {
                int sy = clamp ? Math.clamp(y, 0, height - 1) : Math.floorMod(y, height);
                for (int x = first; x <= lastX; x++) {
                    int sx = clamp ? Math.clamp(x, 0, width - 1) : Math.floorMod(x, width);
                    int at = (((z * height) + sy) * width + sx) * channels * size;
                    value[0] = 0.0F;
                    value[1] = 0.0F;
                    value[2] = 0.0F;
                    value[3] = 1.0F;
                    for (int c = 0; c < channels; c++) {
                        int into = bgr && c < 3 ? 2 - c : c;
                        value[into] = element(source, at + c * size, spec.pixelType());
                    }
                    int position = ((originY + y) * imageWidth + originX + x) * texel;
                    for (int c = 0; c < outChannels; c++) {
                        target.write(out, position + c * target.bytes, value[c]);
                    }
                }
            }
        }
        var device = RenderSystem.getDevice();
        int finalWidth = imageWidth;
        var texture = device.createTexture(() -> "Amethyst pack texture " + spec.path(), GpuTexture.USAGE_TEXTURE_BINDING
            | GpuTexture.USAGE_COPY_DST, target.format, imageWidth, imageHeight, 1, 1);
        textures.add(texture);
        var view = device.createTextureView(texture);
        views.add(view);
        var encoder = device.createCommandEncoder();
        int rowBytes = finalWidth * texel;
        int rows = Math.max(1, STRIP_BYTES / rowBytes);
        for (int y = 0; y < imageHeight; y += rows) {
            int count = Math.min(rows, imageHeight - y);
            encoder.writeToTexture(texture, out.slice(y * rowBytes, count * rowBytes), 0, 0, 0, y, finalWidth, count);
        }
        if (depth > 1) {
            // Edges are handled by the borders and the lookup functions, so the image itself is clamped.
            var filter = blur ? FilterMode.LINEAR : FilterMode.NEAREST;
            return new Bound(view, RenderSystem.getSamplerCache().getClampToEdge(filter),
                PackTranslator.volumeLayoutValue(width, height, depth, columns, clamp, !blur));
        }
        return new Bound(view, sampler(blur, clamp), null);
    }

    private static int channels(String pixelFormat) {
        return switch (pixelFormat) {
            case "RED", "RED_INTEGER", "LUMINANCE", "ALPHA", "DEPTH_COMPONENT" -> 1;
            case "RG", "RG_INTEGER", "LUMINANCE_ALPHA" -> 2;
            case "RGB", "BGR", "RGB_INTEGER", "BGR_INTEGER" -> 3;
            case "RGBA", "BGRA", "RGBA_INTEGER", "BGRA_INTEGER" -> 4;
            default -> 0;
        };
    }

    private static int elementSize(String pixelType) {
        return switch (pixelType) {
            case "UNSIGNED_BYTE", "BYTE" -> 1;
            case "UNSIGNED_SHORT", "SHORT", "HALF_FLOAT" -> 2;
            case "UNSIGNED_INT", "INT", "FLOAT" -> 4;
            default -> 0;
        };
    }

    private static float element(ByteBuffer source, int at, String pixelType) {
        return switch (pixelType) {
            case "UNSIGNED_BYTE" -> (source.get(at) & 0xff) / 255.0F;
            case "BYTE" -> Math.max(source.get(at) / 127.0F, -1.0F);
            case "UNSIGNED_SHORT" -> (source.getShort(at) & 0xffff) / 65535.0F;
            case "SHORT" -> Math.max(source.getShort(at) / 32767.0F, -1.0F);
            case "HALF_FLOAT" -> Float.float16ToFloat(source.getShort(at));
            case "UNSIGNED_INT" -> (float) ((source.getInt(at) & 0xffffffffL) / 4294967295.0);
            case "INT" -> (float) Math.max(source.getInt(at) / 2147483647.0, -1.0);
            case "FLOAT" -> source.getFloat(at);
            default -> 0.0F;
        };
    }

    /** How a texel is stored on the GPU: three-channel formats become four, which every GPU can sample. */
    private record Target(GpuFormat format, int channels, int bytes, int kind) {
        static final int UNORM = 0;
        static final int SNORM = 1;
        static final int HALF = 2;
        static final int FLOAT = 3;

        void write(ByteBuffer out, int at, float value) {
            switch (kind) {
                case UNORM -> {
                    if (bytes == 1) {
                        out.put(at, (byte) Math.round(Math.clamp(value, 0.0F, 1.0F) * 255.0F));
                    } else {
                        out.putShort(at, (short) Math.round(Math.clamp(value, 0.0F, 1.0F) * 65535.0F));
                    }
                }
                case SNORM -> {
                    if (bytes == 1) {
                        out.put(at, (byte) Math.round(Math.clamp(value, -1.0F, 1.0F) * 127.0F));
                    } else {
                        out.putShort(at, (short) Math.round(Math.clamp(value, -1.0F, 1.0F) * 32767.0F));
                    }
                }
                case HALF -> out.putShort(at, Float.floatToFloat16(value));
                default -> out.putFloat(at, value);
            }
        }
    }

    private static Target targetFormat(String internalFormat, int channels) {
        String format = internalFormat.toUpperCase(Locale.ROOT);
        int count = format.startsWith("RGBA") ? 4 : format.startsWith("RGB") ? 3 : format.startsWith("RG") ? 2
            : format.startsWith("R") ? 1 : channels;
        if (format.startsWith("R11F") || format.startsWith("RGB10") || format.startsWith("RGB9")) {
            return new Target(GpuFormat.RGBA16_FLOAT, 4, 2, Target.HALF);
        }
        if (format.endsWith("UI") || format.endsWith("I") && !format.endsWith("SNORM")) {
            // Integer textures are read through integer samplers, which Amethyst does not provide.
            return null;
        }
        int stored = count == 3 ? 4 : count;
        if (format.endsWith("32F")) {
            return new Target(pick(stored, GpuFormat.R32_FLOAT, GpuFormat.RG32_FLOAT, GpuFormat.RGBA32_FLOAT), stored, 4,
                Target.FLOAT);
        }
        if (format.endsWith("16F")) {
            return new Target(pick(stored, GpuFormat.R16_FLOAT, GpuFormat.RG16_FLOAT, GpuFormat.RGBA16_FLOAT), stored, 2,
                Target.HALF);
        }
        if (format.endsWith("16_SNORM")) {
            return new Target(pick(stored, GpuFormat.R16_SNORM, GpuFormat.RG16_SNORM, GpuFormat.RGBA16_SNORM), stored, 2,
                Target.SNORM);
        }
        if (format.endsWith("16")) {
            return new Target(pick(stored, GpuFormat.R16_UNORM, GpuFormat.RG16_UNORM, GpuFormat.RGBA16_UNORM), stored, 2,
                Target.UNORM);
        }
        if (format.endsWith("8_SNORM")) {
            return new Target(pick(stored, GpuFormat.R8_SNORM, GpuFormat.RG8_SNORM, GpuFormat.RGBA8_SNORM), stored, 1,
                Target.SNORM);
        }
        return new Target(pick(stored, GpuFormat.R8_UNORM, GpuFormat.RG8_UNORM, GpuFormat.RGBA8_UNORM), stored, 1,
            Target.UNORM);
    }

    private static GpuFormat pick(int channels, GpuFormat one, GpuFormat two, GpuFormat four) {
        return channels == 1 ? one : channels == 2 ? two : four;
    }

    @Override
    public void close() {
        views.forEach(GpuTextureView::close);
        textures.forEach(GpuTexture::close);
        views.clear();
        textures.clear();
        loaded.clear();
    }
}
