package dev.voidclient.amethyst;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The directives of a pack's {@code shaders.properties}, after preprocessing with the pack's option values: which
 * programs run, the textures packs bind by sampler name, buffer sizes, blending, alpha tests and the switches
 * for the game's own sky, clouds and shadows. Option screens and profiles are read here too. Has no game state.
 */
final class PackProperties {
    /** A texture a pack binds itself: an image file, or raw data with its layout. */
    record TextureSpec(String path, boolean raw, String type, String internalFormat, int width, int height, int depth,
            String pixelFormat, String pixelType, boolean blur, boolean clamp) {
        boolean is3d() {
            return raw && type.equals("TEXTURE_3D");
        }
    }

    /** {@code program.<name>.enabled} conditions, by program name with any world folder in front. */
    final Map<String, String> enabled = new HashMap<>();
    /** {@code texture.<stage>.<sampler>}: textures bound to sampler names in one group of programs. */
    final Map<String, Map<String, TextureSpec>> stageTextures = new HashMap<>();
    /** {@code customTexture.<name>}: samplers by a new name, in every program. */
    final Map<String, TextureSpec> customTextures = new LinkedHashMap<>();
    /** {@code texture.noise}: the image noisetex reads, or null for Amethyst's own noise. */
    TextureSpec noise;
    /**
     * {@code size.buffer.colortexN}: width, height, and 1 when they are fractions of the screen (written with a
     * decimal point, as OptiFine reads them) or 0 when they are pixels.
     */
    final Map<Integer, float[]> bufferSizes = new HashMap<>();
    /** {@code scale.<program>}: draw a full-screen program into part of the screen only. */
    final Map<String, float[]> scales = new HashMap<>();
    /** {@code flip.<program>.colortexN}: whether a program swaps a buffer it did not write. */
    final Map<String, Boolean> flips = new HashMap<>();
    /** {@code blend.<program>} and {@code blend.<program>.colortexN}: four blend factors or "off". */
    final Map<String, String> blends = new HashMap<>();
    /** {@code alphaTest.<program>}: a comparison and reference value, or "off". */
    final Map<String, String> alphaTests = new HashMap<>();
    /** Simple switches such as {@code sun}, {@code moon}, {@code clouds} or {@code shadowEntities}. */
    final Map<String, String> switches = new HashMap<>();
    /** {@code image.<name>}: images programs read and write, by image name. */
    final Map<String, PackStorage.ImageSpec> images = new LinkedHashMap<>();
    /** {@code bufferObject.<index>}: storage buffers, by binding. */
    final Map<Integer, PackStorage.BufferSpec> buffers = new TreeMap<>();
    /** {@code indirect.<program>}: the buffer and byte offset a compute program's work group counts are read from. */
    final Map<String, long[]> indirect = new HashMap<>();
    /** Directives Amethyst could not read. */
    final List<String> unsupported = new ArrayList<>();

    /** {@code screen} and {@code screen.<name>}: the option screens. The main screen has the empty name. */
    final Map<String, List<String>> screens = new LinkedHashMap<>();
    /** {@code screen.columns} and {@code screen.<name>.columns}. */
    final Map<String, Integer> columns = new HashMap<>();
    /** {@code sliders}: options shown as sliders. */
    final List<String> sliders = new ArrayList<>();
    /** {@code profile.<name>}: option settings named together. */
    final Map<String, List<String>> profiles = new LinkedHashMap<>();

    private Map<String, String> macros = Map.of();

    private PackProperties() {}

    /** The words of a value with macros replaced by their values. */
    private List<String> expandedWords(String value) {
        var out = new ArrayList<String>();
        for (String word : words(value)) {
            String expanded = word;
            for (int depth = 0; depth < 8 && macros.containsKey(expanded); depth++) {
                expanded = macros.get(expanded).trim();
            }
            out.add(expanded);
        }
        return out;
    }

    /** Reads preprocessed {@code shaders.properties} text; null gives no directives. */
    static PackProperties parse(String text) {
        return parse(text, Map.of());
    }

    /**
     * Reads preprocessed {@code shaders.properties} text. Macros in image and buffer sizes are expanded, as packs
     * write sizes such as {@code COLORED_LIGHTING 64 COLORED_LIGHTING}.
     */
    static PackProperties parse(String text, Map<String, String> macros) {
        var properties = new PackProperties();
        properties.macros = macros;
        if (text == null) {
            return properties;
        }
        for (String raw : joinLines(text)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            String key = line.substring(0, equals).trim();
            String value = line.substring(equals + 1).trim();
            properties.read(key, value);
        }
        return properties;
    }

    /** Lines with backslash continuations joined, as java.util.Properties reads them. */
    static List<String> joinLines(String text) {
        var out = new ArrayList<String>();
        var pending = new StringBuilder();
        for (String line : text.split("\\R")) {
            String stripped = line.stripTrailing();
            if (stripped.endsWith("\\")) {
                pending.append(stripped, 0, stripped.length() - 1).append(' ');
                continue;
            }
            pending.append(stripped);
            out.add(pending.toString());
            pending.setLength(0);
        }
        if (!pending.isEmpty()) {
            out.add(pending.toString());
        }
        return out;
    }

    private void read(String key, String value) {
        if (key.startsWith("program.") && key.endsWith(".enabled")) {
            enabled.put(key.substring("program.".length(), key.length() - ".enabled".length()), value);
        } else if (key.equals("texture.noise")) {
            noise = texture(value);
        } else if (key.startsWith("texture.")) {
            String rest = key.substring("texture.".length());
            int dot = rest.indexOf('.');
            if (dot > 0) {
                var spec = texture(value);
                if (spec != null) {
                    stageTextures.computeIfAbsent(rest.substring(0, dot), k -> new HashMap<>())
                        .put(rest.substring(dot + 1), spec);
                }
            }
        } else if (key.startsWith("customTexture.")) {
            var spec = texture(value);
            if (spec != null) {
                customTextures.put(key.substring("customTexture.".length()), spec);
            }
        } else if (key.startsWith("size.buffer.")) {
            String buffer = PackTranslator.ALIASES.getOrDefault(key.substring("size.buffer.".length()),
                key.substring("size.buffer.".length()));
            var words = value.split("\\s+");
            if (buffer.startsWith("colortex") && words.length >= 2) {
                try {
                    bufferSizes.put(Integer.parseInt(buffer.substring("colortex".length())),
                        new float[] {Float.parseFloat(words[0]), Float.parseFloat(words[1]),
                            words[0].contains(".") || words[1].contains(".") ? 1.0F : 0.0F});
                } catch (NumberFormatException ignored) {
                    // A size Amethyst cannot read keeps the screen size.
                }
            }
        } else if (key.startsWith("scale.")) {
            var words = value.split("\\s+");
            try {
                float[] scale = new float[3];
                scale[0] = Float.parseFloat(words[0]);
                scale[1] = words.length >= 3 ? Float.parseFloat(words[1]) : 0.0F;
                scale[2] = words.length >= 3 ? Float.parseFloat(words[2]) : 0.0F;
                scales.put(key.substring("scale.".length()), scale);
            } catch (NumberFormatException ignored) {
                // Ignored like an unknown directive.
            }
        } else if (key.startsWith("flip.")) {
            String rest = key.substring("flip.".length());
            int dot = rest.lastIndexOf('.');
            if (dot > 0) {
                String buffer = rest.substring(dot + 1);
                rest = rest.substring(0, dot + 1) + PackTranslator.ALIASES.getOrDefault(buffer, buffer);
            }
            flips.put(rest, value.equalsIgnoreCase("true"));
        } else if (key.startsWith("blend.")) {
            String rest = key.substring("blend.".length());
            int dot = rest.indexOf('.');
            if (dot > 0) {
                String buffer = rest.substring(dot + 1);
                rest = rest.substring(0, dot + 1) + PackTranslator.ALIASES.getOrDefault(buffer, buffer);
            }
            blends.put(rest, value.trim());
        } else if (key.startsWith("alphaTest.")) {
            alphaTests.put(key.substring("alphaTest.".length()), value);
        } else if (key.equals("screen") || key.startsWith("screen.")) {
            String name = key.equals("screen") ? "" : key.substring("screen.".length());
            if (name.endsWith(".columns") || name.equals("columns")) {
                try {
                    columns.put(name.equals("columns") ? "" : name.substring(0, name.length() - ".columns".length()),
                        Integer.parseInt(value));
                } catch (NumberFormatException ignored) {
                    // Two columns, the default.
                }
            } else {
                screens.put(name, words(value));
            }
        } else if (key.equals("sliders")) {
            sliders.addAll(words(value));
        } else if (key.startsWith("profile.")) {
            profiles.put(key.substring("profile.".length()), words(value));
        } else if (key.startsWith("image.")) {
            // image.<name> = <sampler> <format> <internal format> <pixel type> <clear> <relative> <size...>
            var words = expandedWords(value);
            String name = key.substring("image.".length());
            try {
                boolean relative = words.get(5).equalsIgnoreCase("true");
                int count = words.size() - 6;
                float[] size = new float[count];
                for (int i = 0; i < count; i++) {
                    size[i] = Float.parseFloat(words.get(6 + i));
                }
                if (count < 1 || count > 3 || relative && count != 2) {
                    throw new IllegalArgumentException("size");
                }
                images.put(name, new PackStorage.ImageSpec(name, words.get(0), words.get(2), relative ? 2 : count,
                    words.get(4).equalsIgnoreCase("true"), relative, size));
            } catch (RuntimeException exception) {
                unsupported.add(key);
            }
        } else if (key.startsWith("bufferObject.")) {
            // bufferObject.<index> = <bytes> [<relative> <scale x> <scale y>]
            var words = expandedWords(value);
            try {
                int index = Integer.parseInt(key.substring("bufferObject.".length()));
                boolean relative = words.size() >= 4 && words.get(1).equalsIgnoreCase("true");
                buffers.put(index, new PackStorage.BufferSpec(index, Long.parseLong(words.get(0)), relative,
                    relative ? Float.parseFloat(words.get(2)) : 1.0F, relative ? Float.parseFloat(words.get(3)) : 1.0F));
            } catch (RuntimeException exception) {
                unsupported.add(key);
            }
        } else if (key.startsWith("indirect.")) {
            // indirect.<compute program> = <buffer index> <byte offset>: the work group counts come from a buffer.
            var words = words(value);
            try {
                indirect.put(key.substring("indirect.".length()), new long[] {Long.parseLong(words.get(0)),
                    words.size() > 1 ? Long.parseLong(words.get(1)) : 0L});
            } catch (RuntimeException exception) {
                unsupported.add(key);
            }
        } else if (!key.startsWith("uniform.") && !key.startsWith("variable.") && !key.contains(".")
                || key.startsWith("beacon.") || key.startsWith("rain.") || key.startsWith("particles.")
                || key.startsWith("frustum.") || key.startsWith("shadow.")) {
            switches.put(key, value);
        }
    }

    private static List<String> words(String value) {
        var out = new ArrayList<String>();
        for (String word : value.trim().split("\\s+")) {
            if (!word.isEmpty()) {
                out.add(word);
            }
        }
        return out;
    }

    /**
     * Reads a texture value: {@code path} for an image, or
     * {@code path TYPE internalFormat width [height [depth]] pixelFormat pixelType} for raw data. Paths starting
     * with "minecraft:" name the game's own textures, which Amethyst does not bind yet.
     */
    private static TextureSpec texture(String value) {
        var words = value.trim().split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) {
            return null;
        }
        String path = words[0];
        if (words.length == 1) {
            return new TextureSpec(path, false, "TEXTURE_2D", "", 0, 0, 1, "", "", false, false);
        }
        String type = words[1].toUpperCase(Locale.ROOT);
        int dimensions = switch (type) {
            case "TEXTURE_1D" -> 1;
            case "TEXTURE_2D", "TEXTURE_RECTANGLE" -> 2;
            case "TEXTURE_3D" -> 3;
            default -> 0;
        };
        if (dimensions == 0 || words.length < 3 + dimensions + 2) {
            return null;
        }
        try {
            int width = Integer.parseInt(words[3]);
            int height = dimensions >= 2 ? Integer.parseInt(words[4]) : 1;
            int depth = dimensions >= 3 ? Integer.parseInt(words[5]) : 1;
            int at = 3 + dimensions;
            return new TextureSpec(path, true, type.equals("TEXTURE_1D") || type.equals("TEXTURE_RECTANGLE")
                ? "TEXTURE_2D" : type, words[2].toUpperCase(Locale.ROOT), width, height, depth,
                words[at].toUpperCase(Locale.ROOT), words[at + 1].toUpperCase(Locale.ROOT),
                false, false);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * Whether a program runs, from its {@code program.<world>/<name>.enabled} or {@code program.<name>.enabled}
     * condition, evaluated with the option macros. Programs without a condition run.
     */
    boolean programEnabled(String folder, String program, Map<String, String> macros) {
        String condition = folder.isEmpty() ? null : enabled.get(folder + "/" + program);
        if (condition == null) {
            condition = enabled.get(program);
        }
        if (condition == null) {
            return true;
        }
        return PackPreprocessor.evaluate(condition, macros);
    }
}
