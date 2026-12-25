package dev.voidclient.amethyst;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;

/**
 * The options a shader pack offers, found the way OptiFine and Iris find them in the pack's source files, and the
 * values chosen for them. A boolean option is a {@code #define NAME} line, or one commented out as
 * {@code //#define NAME}, whose name some file tests with {@code #ifdef}, {@code #ifndef} or {@code defined}. A
 * value option is {@code #define NAME value // [a b c]}, and a constant option is
 * {@code const float name = value; // [a b c]} or any {@code const bool}. A chosen value is applied by rewriting
 * the line that declares the option as each file is read, as both loaders do. Has no game state.
 */
final class PackOptions {
    enum Kind { BOOLEAN, VALUE, CONST }

    /**
     * One option.
     *
     * @param value the value in the pack's files: {@code true} or {@code false} for booleans
     * @param values the values the option may take, in order; booleans have none
     * @param comment the comment after the declaration, often a description
     */
    record Option(String name, Kind kind, String value, List<String> values, String comment) {
        boolean isBoolean() {
            return kind == Kind.BOOLEAN || kind == Kind.CONST && (value.equals("true") || value.equals("false"))
                && values.isEmpty();
        }
    }

    private static final Pattern DEFINE_ON = Pattern.compile("^[ \\t]*#define[ \\t]+([A-Za-z_]\\w*)[ \\t]*(?://(.*))?$");
    private static final Pattern DEFINE_OFF = Pattern.compile(
        "^[ \\t]*//+[ \\t]*#define[ \\t]+([A-Za-z_]\\w*)[ \\t]*(?://(.*))?$");
    private static final Pattern DEFINE_VALUE = Pattern.compile(
        "^[ \\t]*#define[ \\t]+([A-Za-z_]\\w*)[ \\t]+([^\\s/]+)[ \\t]*//(.*)$");
    private static final Pattern CONSTANT = Pattern.compile(
        "^[ \\t]*const[ \\t]+(int|float|bool)[ \\t]+(\\w+)[ \\t]*=[ \\t]*([^;\\s]+)[ \\t]*;[ \\t]*(?://(.*))?$");
    private static final Pattern VALUES = Pattern.compile("\\[([^\\]]*)\\]");
    private static final Pattern TESTED = Pattern.compile(
        "#[ \\t]*(?:ifdef|ifndef)[ \\t]+([A-Za-z_]\\w*)|defined[ \\t]*\\(?[ \\t]*([A-Za-z_]\\w*)");

    private final Map<String, Option> options = new LinkedHashMap<>();
    private final Map<String, String> chosen = new TreeMap<>();

    /** Options in the order they were found. */
    Map<String, Option> options() {
        return options;
    }

    /** Finds the options of a pack from all its source files, given by path. */
    static PackOptions discover(Map<String, String> files) {
        var found = new PackOptions();
        var tested = new HashSet<String>();
        for (var text : files.values()) {
            var match = TESTED.matcher(text);
            while (match.find()) {
                tested.add(match.group(1) != null ? match.group(1) : match.group(2));
            }
        }
        // Settings files declare most options, so they are read first and win when a name appears twice.
        var paths = new ArrayList<>(files.keySet());
        paths.sort((a, b) -> Boolean.compare(!settingsFile(a), !settingsFile(b)));
        for (var path : paths) {
            for (String line : files.get(path).split("\\R")) {
                found.read(line, tested);
            }
        }
        return found;
    }

    private static boolean settingsFile(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.contains("setting") || lower.contains("option") || lower.contains("config");
    }

    private void read(String line, Set<String> tested) {
        if (line.length() > 400 || !(line.contains("#define") || line.contains("const"))) {
            return;
        }
        Matcher match = DEFINE_VALUE.matcher(line);
        if (match.matches()) {
            var values = VALUES.matcher(match.group(3));
            if (values.find()) {
                add(new Option(match.group(1), Kind.VALUE, match.group(2), split(values.group(1)),
                    comment(match.group(3))));
            }
            return;
        }
        match = DEFINE_ON.matcher(line);
        if (match.matches()) {
            if (tested.contains(match.group(1)) && !internal(match.group(1))) {
                add(new Option(match.group(1), Kind.BOOLEAN, "true", List.of(), comment(match.group(2))));
            }
            return;
        }
        match = DEFINE_OFF.matcher(line);
        if (match.matches()) {
            if (tested.contains(match.group(1)) && !internal(match.group(1))) {
                add(new Option(match.group(1), Kind.BOOLEAN, "false", List.of(), comment(match.group(2))));
            }
            return;
        }
        match = CONSTANT.matcher(line);
        if (match.matches()) {
            String comment = match.group(4) == null ? "" : match.group(4);
            var values = VALUES.matcher(comment);
            if (values.find()) {
                add(new Option(match.group(2), Kind.CONST, match.group(3), split(values.group(1)), comment(comment)));
            } else if (match.group(1).equals("bool")) {
                add(new Option(match.group(2), Kind.CONST, match.group(3), List.of(), comment(comment)));
            }
        }
    }

    /** Names the loader or the language sets, which are never options. */
    private static boolean internal(String name) {
        return name.startsWith("MC_") || name.startsWith("AMETHYST") || name.startsWith("GL_") || name.startsWith("IS_IRIS")
            || name.equals("VSH") || name.equals("FSH") || name.equals("GSH") || name.equals("CSH");
    }

    private void add(Option option) {
        options.putIfAbsent(option.name(), option);
    }

    private static List<String> split(String values) {
        var out = new ArrayList<String>();
        for (String value : values.trim().split("\\s+")) {
            if (!value.isEmpty() && !out.contains(value)) {
                out.add(value);
            }
        }
        return out;
    }

    private static String comment(String text) {
        if (text == null) {
            return "";
        }
        return VALUES.matcher(text).replaceAll("").trim();
    }

    // ---------------------------------------------------------------------------------------------------------
    // Chosen values

    /** The value an option has now: the chosen one, or the pack's own. */
    String value(String name) {
        String value = chosen.get(name);
        if (value != null) {
            return value;
        }
        var option = options.get(name);
        return option == null ? null : option.value();
    }

    /** Chooses a value; the pack's own value removes the choice. */
    void set(String name, String value) {
        var option = options.get(name);
        if (option == null) {
            return;
        }
        if (value != null && !allows(option, value)) {
            // Iris and OptiFine drop a saved value the pack does not list, such as one saved by an older version of
            // the pack; using it can push an effect far past what the pack was made for (bloom 15 times too
            // strong, say).
            LoggerFactory.getLogger("Amethyst Renderer").warn(
                "Ignoring shader pack option {}={}: the pack allows only {}", name, value,
                option.isBoolean() ? "true or false" : option.values());
            return;
        }
        if (value == null || value.equals(option.value())) {
            chosen.remove(name);
        } else {
            chosen.put(name, value);
        }
    }

    /** Whether an option may take a value: booleans true or false, listed options one of their values. */
    static boolean allows(Option option, String value) {
        if (option.isBoolean()) {
            return value.equals("true") || value.equals("false");
        }
        if (option.values().isEmpty() || option.values().contains(value) || value.equals(option.value())) {
            return true;
        }
        try {
            // "0.10" and "0.1" are the same choice.
            double number = Double.parseDouble(value);
            for (var allowed : option.values()) {
                if (Double.parseDouble(allowed) == number) {
                    return true;
                }
            }
        } catch (NumberFormatException ignored) {
            // Not numbers: only the exact spelling matches.
        }
        return false;
    }

    /** The values chosen that differ from the pack's own. */
    Map<String, String> chosen() {
        return Collections.unmodifiableMap(chosen);
    }

    void reset() {
        chosen.clear();
    }

    /**
     * Reads saved choices from the first of these files that exists, in the {@code NAME=value} form Iris and
     * OptiFine also use.
     */
    void load(Path... files) {
        for (var file : files) {
            if (file == null || !Files.isRegularFile(file)) {
                continue;
            }
            var properties = new Properties();
            try (var in = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
                properties.load(in);
            } catch (IOException | IllegalArgumentException exception) {
                continue;
            }
            chosen.clear();
            for (var name : properties.stringPropertyNames()) {
                set(name, properties.getProperty(name).trim());
            }
            return;
        }
    }

    void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        var out = new StringBuilder("# Amethyst Renderer shader pack options\n");
        chosen.forEach((name, value) -> out.append(name).append('=').append(value).append('\n'));
        Files.writeString(file, out.toString(), StandardCharsets.ISO_8859_1);
    }

    /** The options' state as preprocessor macros: booleans that are on, and every value option. */
    Map<String, String> macros() {
        var macros = new LinkedHashMap<String, String>();
        for (var option : options.values()) {
            String value = value(option.name());
            if (option.kind() == Kind.BOOLEAN) {
                if (value.equals("true")) {
                    macros.put(option.name(), "");
                }
            } else if (option.kind() == Kind.VALUE) {
                macros.put(option.name(), value);
            }
        }
        return macros;
    }

    /** Rewrites the lines of one file that declare options with a chosen value. */
    String apply(String text) {
        if (text == null || chosen.isEmpty()) {
            return text;
        }
        for (var entry : chosen.entrySet()) {
            var option = options.get(entry.getKey());
            if (option == null || !text.contains(option.name())) {
                continue;
            }
            String name = Pattern.quote(option.name());
            String value = Matcher.quoteReplacement(entry.getValue());
            switch (option.kind()) {
                case BOOLEAN -> {
                    if (entry.getValue().equals("true")) {
                        text = Pattern.compile("(?m)^([ \\t]*)//+[ \\t]*(#define[ \\t]+" + name + "(?![\\w]))")
                            .matcher(text).replaceAll("$1$2");
                    } else {
                        text = Pattern.compile("(?m)^([ \\t]*)(#define[ \\t]+" + name + "[ \\t]*(?://.*)?)$")
                            .matcher(text).replaceAll("$1//$2");
                    }
                }
                case VALUE -> text = Pattern.compile("(?m)^([ \\t]*#define[ \\t]+" + name + "[ \\t]+)[^\\s/]+")
                    .matcher(text).replaceAll("$1" + value);
                case CONST -> text = Pattern.compile("(?m)^([ \\t]*const[ \\t]+\\w+[ \\t]+" + name
                    + "[ \\t]*=[ \\t]*)[^;\\s]+").matcher(text).replaceAll("$1" + value);
            }
        }
        return text;
    }
}
