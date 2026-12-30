package dev.voidclient.amethyst;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of the C preprocessor that shader packs lean on before Amethyst can read them: it inlines includes
 * and keeps only the code that {@code #if}, {@code #ifdef} and their kin select, with the pack's own defines
 * and the ones the loader sets, such as {@code MC_VERSION}. {@code #define} lines stay in the output so the
 * game's compiler still expands the macros in the code. Packs commonly include one file from both stages and
 * pick the half they need with {@code #ifdef VSH}, so without this the translator would see both halves.
 */
final class PackPreprocessor {
    private static final Pattern DIRECTIVE = Pattern.compile("^\\s*#\\s*(\\w+)(.*)$");
    private static final Pattern CONDITIONAL = Pattern.compile("^\\s*#\\s*(if|ifdef|ifndef|elif|else|endif)\\b.*$");
    private static final Pattern DEFINE = Pattern.compile("^\\s*([A-Za-z_]\\w*)(\\([^)]*\\))?\\s*(.*)$");
    private static final Pattern INCLUDE = Pattern.compile("^\\s*[\"<]([^\">]+)[\">]");
    private static final int MAX_DEPTH = 24;

    /** Reads a file of the pack by its path from the shaders folder, such as {@code /lib/common.glsl}. */
    interface Source {
        String read(String path) throws IOException;
        default LinesCache lexicalCache() { return null; }
    }

    // Per pack-load only. Cache immutable lexical input, NEVER conditional state, include expansion,
    // paths, or output. The same include can yield different code even within the same program.
    private record Lines(List<String> lines, String[] names, String[] arguments) {}
    static final class LinesCache {
        private final Map<String, Lines> data = new java.util.IdentityHashMap<>();
        private int chars, lines;
        Lines get(String text) {
            var known = data.get(text);
            if (known != null) return known;
            if (data.size() >= 2048 || text.length() > 262144 || chars + text.length() > 2_000_000) return null;
            var raw = splitLines(text);
            if (lines + raw.size() > 65536) return new Lines(raw, null, null);
            var names = new String[raw.size()];
            var arguments = new String[raw.size()];
            for (int i = 0; i < raw.size(); i++) {
                String line = raw.get(i);
                if (line.indexOf('#') < 0) continue;
                var m = DIRECTIVE.matcher(line);
                if (m.matches()) { names[i] = m.group(1); arguments[i] = stripComments(m.group(2)).trim(); }
            }
            var value = new Lines(raw, names, arguments);
            data.put(text, value); chars += text.length(); lines += raw.size();
            return value;
        }
    }
    private static List<String> splitLines(String text) {
        return joinContinuations(text.replace("\r\n", "\n").replace('\r', '\n'));
    }
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/");
    private static final Pattern WHITE = Pattern.compile("\\s+");
    private static final Pattern WITHOUT_DISTANT = Pattern.compile("!\\s*defined\\s*\\(?\\s*DISTANT_HORIZONS\\b");
    private static final String FAR_EDGE = "(?:far|far\\s*\\*\\s*([\\d.]+)|([\\d.]+)\\s*\\*\\s*far)";
    private static final Pattern EDGE_FADE = Pattern.compile(
        "\\bsmoothstep\\s*\\(\\s*" + FAR_EDGE + "\\s*,\\s*" + FAR_EDGE + "\\s*,");

    /** Complementary Reimagined: how much of the render distance lies between the player and a pixel. */
    private static final Pattern EDGE_SHARE = Pattern.compile(
        "(max\\s*\\(\\s*length\\s*\\([^()]*\\)\\s*,\\s*abs\\s*\\([^()]*\\)\\s*\\)\\s*/\\s*)far\\b");

    private final Source source;
    /** DISTANT_HORIZONS, and the names a pack defines only with it, such as Complementary's DH_BLENDING. */
    private final Set<String> distantNames = new HashSet<>(List.of("DISTANT_HORIZONS"));
    /** Whether the program draws real chunks, whose fade at the render distance is moved away. */
    private boolean nearWorld;
    /** Whether the program draws distant terrain or water. */
    private boolean distantWorld;
    /** How many open conditionals select code the pack keeps for distant terrain, across includes. */
    private int distantBranches;
    private final Map<String, String> macros = new HashMap<>();
    private final Map<String, String> cache = new HashMap<>();
    /** Each macro's parameters and body as written, to notice when a pack defines one again differently. */
    private final Map<String, String> bodies = new HashMap<>();
    private final StringBuilder out = new StringBuilder();
    private int version = 120;
    private boolean compatibility;
    private final List<String> missing = new ArrayList<>();
    private String error;

    private PackPreprocessor(Source source, Map<String, String> predefined) {
        this.source = source;
        macros.putAll(predefined);
    }

    /** The result: the selected code, the highest {@code #version} seen and includes that were not found. */
    record Result(String text, int version, boolean compatibility, List<String> missing, String error) {}

    /**
     * Processes one program file.
     *
     * @param path the file's path from the shaders folder, used for relative includes
     */
    static Result process(String text, String path, Source source, Map<String, String> predefined) throws IOException {
        var processor = new PackPreprocessor(source, predefined);
        processor.nearWorld = path.substring(path.lastIndexOf('/') + 1).startsWith("gbuffers_") && path.endsWith(".fsh");
        processor.distantWorld = path.substring(path.lastIndexOf('/') + 1).startsWith("dh_") && path.endsWith(".fsh");
        processor.run(text, folder(path), 0);
        return new Result(processor.out.toString(), processor.version, processor.compatibility, processor.missing,
            processor.error);
    }

    private static String folder(String path) {
        return path.substring(0, path.lastIndexOf('/') + 1);
    }

    private static final Pattern DITHERED_FADE = Pattern.compile(
        "\\b\\w*(?:DH|Dh|dh)\\w*[Ff]ade\\w*\\s*\\([^()]*\\)\\s*<\\s*\\w*[Dd]ither\\w*");

    /** One level of conditional nesting. */
    private static final class Branch {
        final boolean parentActive;
        boolean taken;
        boolean active;
        /** Whether this branch, and whether its #else, is there for distant terrain. */
        boolean distant;
        boolean distantElse;

        Branch(boolean parentActive, boolean condition) {
            this.parentActive = parentActive;
            this.active = parentActive && condition;
            this.taken = condition;
        }
    }

    /** Notes whether a branch of a conditional holds code for distant terrain. */
    private void mark(Branch branch, String condition, boolean unless) {
        boolean named = IDENTIFIER.matcher(stripComments(condition)).results()
            .anyMatch(name -> distantNames.contains(name.group()));
        boolean without = named && (unless || WITHOUT_DISTANT.matcher(condition).find());
        distant(branch, named && !without);
        branch.distantElse |= without;
    }

    private void distant(Branch branch, boolean distant) {
        if (branch.distant != distant) distantBranches += distant ? 1 : -1;
        branch.distant = distant;
    }

    /**
     * Moves away the fade that packs give the real chunks at the render distance when distant terrain is on. Distant
     * Horizons draws its terrain under the real chunks there, which shows as they fade. Amethyst leaves those chunks
     * out of distant terrain, so the fade took the water off the last chunk or two and showed the dark seabed as a
     * band around the player. Only a smoothstep between two distances near {@code far}, the share of {@code far}
     * a pixel is away, and steps measured from {@code dhNearPlane}, are changed, and pixels are no longer discarded by
     * comparing a fade function named after Distant Horizons with the dither.
     */
    private static String withoutEdgeFade(String line) {
        line = DITHERED_FADE.matcher(line).replaceAll("false");
        if (!line.contains("far")) return line;
        if (line.contains("dhNearPlane")) return line.replaceAll("\\bfar\\b", "(far * 1000.0)");
        line = EDGE_SHARE.matcher(line).replaceAll("$1(far * 1000.0)");
        return EDGE_FADE.matcher(line).replaceAll(match -> {
            for (int group = 1; group <= 4; group++) {
                if (match.group(group) != null && Float.parseFloat(match.group(group)) < 0.85F) {
                    return Matcher.quoteReplacement(match.group());
                }
            }
            return Matcher.quoteReplacement(match.group().replaceAll("\\bfar\\b", "(far * 1000.0)"));
        });
    }

    /** Cursed Fog: the share of fog on distant terrain, which starts at the player and is thick only at its far end. */
    private static final Pattern DISTANT_FOG = Pattern.compile("\\bclamp\\s*\\(\\s*\\(\\s*(\\w+)\\s*-\\s*dhNearPlane\\s*\\)"
        + "\\s*/\\s*\\(\\s*dhFarPlane\\s*-\\s*\\1\\s*\\)\\s*,\\s*0[.0f]*\\s*,\\s*1[.0f]*\\s*\\)");

    /** MCVHSV2: a distant pixel's place, taken from its depth with the projection of the real terrain. */
    private static final Pattern MISPLACED = Pattern.compile(
        "=\\s*TransformScreenToWorldPoint\\s*\\(\\s*\\w+\\s*\\)\\s*\\*\\s*float\\s*\\(\\s*dhRenderDistance\\s*\\)");
    /** In programs whose distant fog was replaced by that of the real terrain's full-screen program. */
    static final String NEAR_FOG = "amethystF_far * float(FOG_DISTANCE)";

    /**
     * Gives distant terrain the fog of the real terrain. Cursed Fog adds its fog in a full-screen program that skips
     * distant terrain, also on Iris: the land around the player was hidden by white fog, and dark hills stood behind it.
     * The formula is the pack's own FogExp2 with its FOG_DISTANCE option. MCVHSV2 measured the fog of distant terrain
     * with the wrong projection, so it was thick right behind the real terrain; its real terrain has fog by distance.
     * It also lit the distant sea floor like open land.
     */
    private String likeNearTerrain(String line) {
        if (line.contains("dhFarPlane") && macros.containsKey("FOG_DISTANCE")) {
            return DISTANT_FOG.matcher(line).replaceAll("(1.0 - exp(-pow($1 / " + NEAR_FOG + ", 2.0) / log(2.0)))");
        }
        // Its full-screen program also takes most of the color out of the fog, which is orange at sunset.
        if (line.strip().equals("vec3 fog_color = fogColor;") && macros.containsKey("FOG_DISTANCE")) {
            return line + " fog_color = mix(vec3((fog_color.r + fog_color.g + fog_color.b) / 3.0), fog_color, 0.35);";
        }
        if (line.strip().equals("output.rgb *= sky_light;")) {
            return "output.rgb *= sky_light * pow(clamp(lmcoord.y, 0.0, 1.0), 3.0);";
        }
        return !line.contains("dhRenderDistance") ? line : MISPLACED.matcher(line).replaceAll(
            "= vec3(amethystDistance() * dhFarPlane / float(dhRenderDistance), 0.0, 0.0)");
    }

    private void run(String text, String directory, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("Includes nested too deeply");
        }
        var cache = source.lexicalCache();
        var parsed = cache == null ? null : cache.get(text);
        var lines = parsed == null ? splitLines(text) : parsed.lines;
        var branches = new ArrayDeque<Branch>();
        boolean inComment = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            boolean active = branches.isEmpty() || branches.peek().active;
            if (!inComment && line.indexOf('#') >= 0) {
                boolean saved = parsed != null && parsed.names != null;
                var match = saved ? null : DIRECTIVE.matcher(line);
                if (saved ? parsed.names[i] != null : match.matches()) {
                    String name = saved ? parsed.names[i] : match.group(1);
                    String rest = saved ? parsed.arguments[i] : stripComments(match.group(2)).trim();
                    switch (name) {
                        case "ifdef" -> branches.push(new Branch(active, macros.containsKey(firstWord(rest))));
                        case "ifndef" -> branches.push(new Branch(active, !macros.containsKey(firstWord(rest))));
                        case "if" -> branches.push(new Branch(active, active && evaluate(rest)));
                        case "elif" -> {
                            var branch = branches.peek();
                            if (branch != null) {
                                boolean condition = !branch.taken && branch.parentActive && evaluate(rest);
                                branch.active = branch.parentActive && condition;
                                branch.taken |= condition;
                                mark(branch, rest, false);
                            }
                        }
                        case "else" -> {
                            var branch = branches.peek();
                            if (branch != null) {
                                branch.active = branch.parentActive && !branch.taken;
                                distant(branch, branch.distantElse);
                                branch.taken = true;
                            }
                        }
                        case "endif" -> {
                            if (!branches.isEmpty()) {
                                distant(branches.pop(), false);
                            }
                        }
                        default -> {
                            if (active) {
                                directive(name, rest, line, directory, depth);
                            }
                        }
                    }
                    if (name.equals("if") || name.equals("ifdef") || name.equals("ifndef")) {
                        mark(branches.peek(), rest, name.equals("ifndef"));
                    }
                    out.append('\n');
                    continue;
                }
            }
            if (active) {
                out.append(nearWorld && distantBranches > 0 ? withoutEdgeFade(line)
                    : distantWorld ? likeNearTerrain(line) : line);
            }
            out.append('\n');
            inComment = endsInComment(line, inComment);
        }
    }

    private void directive(String name, String rest, String line, String directory, int depth) throws IOException {
        switch (name) {
            case "define" -> {
                var define = DEFINE.matcher(rest);
                if (define.matches()) {
                    if (distantBranches > 0) distantNames.add(define.group(1));
                    // Function-like macros are kept for the compiler but count as defined here.
                    macros.put(define.group(1), define.group(2) != null ? "1" : define.group(3).trim());
                    // OpenGL drivers let a pack define a macro again with a different body; glslang does not, so
                    // the old one is removed first.
                    String body = (define.group(2) == null ? "" : white(define.group(2), ""))
                        + "|" + white(define.group(3).trim(), " ");
                    String before = bodies.put(define.group(1), body);
                    if (before != null && !before.equals(body)) {
                        out.append("#undef ").append(define.group(1)).append('\n');
                    }
                }
                out.append(line);
            }
            case "undef" -> {
                macros.remove(firstWord(rest));
                bodies.remove(firstWord(rest));
                out.append(line);
            }
            case "include" -> {
                var include = INCLUDE.matcher(rest);
                if (!include.find()) {
                    return;
                }
                String file = include.group(1);
                String path = normalize(file.startsWith("/") ? file : directory + file);
                String text = cache.get(path);
                if (text == null) {
                    text = source.read(path);
                    if (text == null) {
                        missing.add(path);
                        return;
                    }
                    cache.put(path, text);
                }
                run(text, folder(path), depth + 1);
            }
            case "version" -> {
                var words = rest.split("\\s+");
                try {
                    version = Math.max(version, Integer.parseInt(words[0]));
                } catch (NumberFormatException ignored) {
                    // Keep the version seen so far.
                }
                compatibility |= rest.contains("compatibility");
            }
            case "error" -> {
                // Packs stop programs that their options turn off this way.
                if (error == null) {
                    error = rest;
                }
            }
            default -> out.append(line);
        }
    }

    private static List<String> joinContinuations(String text) {
        var lines = new ArrayList<String>();
        var pending = new StringBuilder();
        int joined = 0;
        for (String line : text.split("\n", -1)) {
            // A continuation never swallows a conditional: Photon ends an if( \ ... ) \ just before #else,
            // and Iris reads directives line by line before joining what is left.
            if (joined > 0 && CONDITIONAL.matcher(line).matches()) {
                lines.add(pending.toString());
                for (int i = 0; i < joined - 1; i++) {
                    lines.add("");
                }
                pending.setLength(0);
                joined = 0;
            }
            if (line.endsWith("\\")) {
                pending.append(line, 0, line.length() - 1).append(' ');
                joined++;
                continue;
            }
            if (ShaderPack.FAST_SOURCE && joined == 0) {
                lines.add(line);
                continue;
            }
            pending.append(line);
            lines.add(pending.toString());
            // Keep the line count, so compiler errors point near the right place.
            for (int i = 0; i < joined; i++) {
                lines.add("");
            }
            pending.setLength(0);
            joined = 0;
        }
        return lines;
    }

    /** Whether a block comment is still open at the end of the line. */
    private static boolean endsInComment(String line, boolean inComment) {
        int i = 0;
        while (i < line.length()) {
            if (inComment) {
                int end = line.indexOf("*/", i);
                if (end < 0) {
                    return true;
                }
                inComment = false;
                i = end + 2;
            } else {
                int line2 = line.indexOf("//", i);
                int block = line.indexOf("/*", i);
                if (block < 0 || line2 >= 0 && line2 < block) {
                    return false;
                }
                inComment = true;
                i = block + 2;
            }
        }
        return inComment;
    }

    private static String stripComments(String text) {
        if (ShaderPack.FAST_SOURCE) {
            if (text.indexOf("/*") >= 0) text = BLOCK_COMMENT.matcher(text).replaceAll(" ");
        } else text = text.replaceAll("/\\*.*?\\*/", " ");
        int comment = text.indexOf("//");
        if (comment >= 0) {
            text = text.substring(0, comment);
        }
        int open = text.indexOf("/*");
        return open >= 0 ? text.substring(0, open) : text;
    }

    private static String white(String text, String replacement) {
        if (!ShaderPack.FAST_SOURCE) return text.replaceAll("\\s+", replacement);
        for (int i=0; i<text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ' || c >= '\t' && c <= '\r') return WHITE.matcher(text).replaceAll(replacement);
        }
        return text;
    }
    private static String firstWord(String text) {
        var words = text.trim().split("[\\s(]+");
        return words.length == 0 ? "" : words[0];
    }

    static String normalize(String path) {
        var parts = new ArrayList<String>();
        for (var part : path.split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (!parts.isEmpty()) {
                    parts.removeLast();
                }
            } else {
                parts.add(part);
            }
        }
        return "/" + String.join("/", parts);
    }

    // ---------------------------------------------------------------------------------------------------------
    // #if expressions

    private static final Pattern DEFINED = Pattern.compile("defined\\s*(?:\\(\\s*(\\w+)\\s*\\)|(\\w+))");
    private static final Pattern IDENTIFIER = Pattern.compile("\\b[A-Za-z_]\\w*\\b");

    /**
     * Evaluates a condition from shaders.properties, such as {@code TAA && !RETRO_FILTER}: names are macros,
     * which count as true when defined without a value, and {@code true} and {@code false} are themselves.
     */
    static boolean evaluate(String expression, Map<String, String> macros) {
        var processor = new PackPreprocessor(path -> null, macros);
        processor.macros.put("true", "1");
        processor.macros.put("false", "0");
        return processor.evaluate(expression);
    }

    boolean evaluate(String expression) {
        String text = expand(expression, 0);
        try {
            var parser = new Parser(text);
            double value = parser.ternary();
            return value != 0;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private String expand(String text, int depth) {
        Matcher defined = DEFINED.matcher(text);
        text = defined.replaceAll(match -> {
            String name = match.group(1) != null ? match.group(1) : match.group(2);
            return macros.containsKey(name) ? "1" : "0";
        });
        if (depth > 16) {
            return text;
        }
        Matcher identifiers = IDENTIFIER.matcher(text);
        var result = new StringBuilder();
        boolean changed = false;
        while (identifiers.find()) {
            String name = identifiers.group();
            String value = macros.get(name);
            String replacement;
            if (value == null) {
                replacement = "0";
            } else {
                replacement = "(" + (value.isEmpty() ? "1" : stripComments(value)) + ")";
                changed = true;
            }
            identifiers.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        identifiers.appendTail(result);
        return changed ? expand(result.toString(), depth + 1) : result.toString();
    }

    /** A small expression parser over numbers and the C operators, from lowest to highest precedence. */
    private static final class Parser {
        private final String text;
        private int at;

        Parser(String text) {
            this.text = text;
        }

        double ternary() {
            double condition = or();
            if (take("?")) {
                double yes = ternary();
                expect(":");
                double no = ternary();
                return condition != 0 ? yes : no;
            }
            return condition;
        }

        private double or() {
            double value = and();
            while (take("||")) {
                double right = and();
                value = value != 0 || right != 0 ? 1 : 0;
            }
            return value;
        }

        private double and() {
            double value = bitOr();
            while (take("&&")) {
                double right = bitOr();
                value = value != 0 && right != 0 ? 1 : 0;
            }
            return value;
        }

        private double bitOr() {
            double value = bitXor();
            while (peek("|") && !peek("||")) {
                at++;
                value = (long) value | (long) bitXor();
            }
            return value;
        }

        private double bitXor() {
            double value = bitAnd();
            while (take("^")) {
                value = (long) value ^ (long) bitAnd();
            }
            return value;
        }

        private double bitAnd() {
            double value = equality();
            while (peek("&") && !peek("&&")) {
                at++;
                value = (long) value & (long) equality();
            }
            return value;
        }

        private double equality() {
            double value = relation();
            while (true) {
                if (take("==")) {
                    value = value == relation() ? 1 : 0;
                } else if (take("!=")) {
                    value = value != relation() ? 1 : 0;
                } else {
                    return value;
                }
            }
        }

        private double relation() {
            double value = shift();
            while (true) {
                if (take("<=")) {
                    value = value <= shift() ? 1 : 0;
                } else if (take(">=")) {
                    value = value >= shift() ? 1 : 0;
                } else if (peek("<") && !peek("<<")) {
                    at++;
                    value = value < shift() ? 1 : 0;
                } else if (peek(">") && !peek(">>")) {
                    at++;
                    value = value > shift() ? 1 : 0;
                } else {
                    return value;
                }
            }
        }

        private double shift() {
            double value = additive();
            while (true) {
                if (take("<<")) {
                    value = (long) value << (long) additive();
                } else if (take(">>")) {
                    value = (long) value >> (long) additive();
                } else {
                    return value;
                }
            }
        }

        private double additive() {
            double value = multiplicative();
            while (true) {
                if (take("+")) {
                    value += multiplicative();
                } else if (take("-")) {
                    value -= multiplicative();
                } else {
                    return value;
                }
            }
        }

        private double multiplicative() {
            double value = unary();
            while (true) {
                if (take("*")) {
                    value *= unary();
                } else if (take("/")) {
                    double right = unary();
                    value = right == 0 ? 0 : value / right;
                } else if (take("%")) {
                    double right = unary();
                    value = right == 0 ? 0 : value % right;
                } else {
                    return value;
                }
            }
        }

        private double unary() {
            if (take("!")) {
                return unary() == 0 ? 1 : 0;
            }
            if (take("-")) {
                return -unary();
            }
            if (take("+")) {
                return unary();
            }
            if (take("~")) {
                return ~(long) unary();
            }
            return primary();
        }

        private double primary() {
            skip();
            if (take("(")) {
                double value = ternary();
                expect(")");
                return value;
            }
            int start = at;
            while (at < text.length() && (Character.isLetterOrDigit(text.charAt(at)) || text.charAt(at) == '.')) {
                at++;
            }
            String number = text.substring(start, at).toLowerCase(Locale.ROOT);
            if (number.isEmpty()) {
                throw new IllegalArgumentException("Expected a number in " + text);
            }
            if (number.startsWith("0x")) {
                return Long.parseLong(number.substring(2).replaceAll("[ul]+$", ""), 16);
            }
            return Double.parseDouble(number.replaceAll("[ulf]+$", ""));
        }

        private void skip() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }

        private boolean peek(String token) {
            skip();
            return text.startsWith(token, at);
        }

        private boolean take(String token) {
            if (peek(token)) {
                at += token.length();
                return true;
            }
            return false;
        }

        private void expect(String token) {
            if (!take(token)) {
                throw new IllegalArgumentException("Expected " + token + " in " + text);
            }
        }
    }
}
