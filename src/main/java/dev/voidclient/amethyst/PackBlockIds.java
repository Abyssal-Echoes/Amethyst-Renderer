package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voidclient.amethyst.mixin.TextureAtlasAccessor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.slf4j.LoggerFactory;

/**
 * Tells shader packs which block a terrain surface belongs to. Packs number blocks in their
 * {@code block.properties} and read the number from the {@code mc_Entity} vertex attribute, to make plants wave,
 * leaves glow through, water reflect and ores shine. Amethyst's terrain vertices do not carry block ids, so this
 * builds an image the size of the block atlas holding each sprite's block number; the translated programs look
 * it up by texture coordinate. Sprites are matched to blocks by name, as in {@code oak_leaves} or
 * {@code grass_block_top}. Packs also number states of a block apart, such as a lit and an unlit furnace or the two
 * halves of tall grass; those are told apart by the textures their models use.
 */
final class PackBlockIds {
    private static final List<String> SUFFIXES = List.of("_top", "_side", "_bottom", "_front", "_back", "_end",
        "_still", "_flow", "_overlay", "_inner", "_outer", "_on", "_off", "_lit", "_upper", "_lower", "_base",
        "_tip", "_frustum", "_middle", "_merge", "_particle", "_open", "_closed", "_inventory", "_snow", "_tip_merge",
        "_stalk", "_bulb", "_head", "_body", "_plant", "_crop", "_stem", "_vertical", "_horizontal", "_hanging",
        "_singleleaf", "_large_leaves", "_small_leaves", "_leaves", "_noside", "_noside1", "_noside2", "_noside3",
        "_occupied", "_empty", "_full", "_powered", "_unpowered", "_trigger", "_active", "_inactive", "_bloom",
        "_compass", "_dust_dot", "_dust_line0", "_dust_line1", "_post", "_cross", "_flower");

    private PackBlockIds() {}

    /** Reads {@code block.properties} (already preprocessed) into block names and their numbers. */
    static Map<String, Integer> parse(String properties) {
        return parse(properties, "block.");
    }

    /** One block an entry names: the states with all of {@code properties} have the number {@code id}. */
    record Rule(String block, Map<String, String> properties, int id) {
        boolean matches(BlockState state) {
            for (var wanted : properties.entrySet()) {
                var property = state.getBlock().getStateDefinition().getProperty(wanted.getKey());
                // A property the block does not have is ignored, as in Iris.
                if (property != null && !value(state, property).equals(wanted.getValue())) return false;
            }
            return true;
        }

        private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
            return property.getName(state.getValue(property));
        }
    }

    /** The entries of {@code block.properties} by block name, in order: the first that matches a state counts. */
    static Map<String, List<Rule>> rules(String properties) {
        var rules = new HashMap<String, List<Rule>>();
        read(properties, "block.", rule -> rules.computeIfAbsent(rule.block, key -> new ArrayList<>()).add(rule));
        return rules;
    }

    /** Reads {@code block.properties}, {@code entity.properties} or {@code item.properties} by its key prefix. */
    static Map<String, Integer> parse(String properties, String prefix) {
        var ids = new HashMap<String, Integer>();
        read(properties, prefix, rule -> ids.putIfAbsent(rule.block, rule.id));
        return ids;
    }

    private static void read(String properties, String prefix, Consumer<Rule> rules) {
        if (properties == null) {
            return;
        }
        for (String line : properties.split("\\R")) {
            line = line.trim();
            if (!line.startsWith(prefix) || !line.contains("=")) {
                continue;
            }
            int id;
            try {
                id = Integer.parseInt(line.substring(prefix.length(), line.indexOf('=')).trim());
            } catch (NumberFormatException exception) {
                continue;
            }
            for (String token : line.substring(line.indexOf('=') + 1).trim().split("\\s+")) {
                if (token.isEmpty()) {
                    continue;
                }
                String[] parts = token.split(":");
                int block = parts.length >= 2 && !parts[1].contains("=") ? 1 : 0;
                if (parts.length == 0 || parts[block].contains("=")) {
                    continue;
                }
                var wanted = new HashMap<String, String>();
                for (int i = block + 1; i < parts.length; i++) {
                    int equals = parts[i].indexOf('=');
                    if (equals > 0) wanted.put(parts[i].substring(0, equals), parts[i].substring(equals + 1));
                }
                rules.accept(new Rule(parts[block], wanted, id));
            }
        }
    }

    /**
     * The number of a sprite the given states use, or -1. A texture can hold only one number, so where its states
     * differ (the sides of a furnace, lit or not) the block's usual state decides, else most of them.
     */
    static int idFor(String sprite, List<BlockState> users, Map<String, List<Rule>> rules, Map<String, Integer> ids) {
        String block = blockFor(sprite, ids);
        List<BlockState> states = block == null ? users
            : users.stream().filter(state -> name(state).equals(block)).toList();
        // Fluids and textures drawn by code belong to no model: the name is all there is.
        if (states.isEmpty()) return block == null ? -1 : ids.get(block);
        // Dirt is also the underside of farmland: a texture shared with a block the pack gives no number has none.
        if (block == null && !states.stream().allMatch(state -> rules.containsKey(name(state)))) return -1;
        var votes = new LinkedHashMap<Integer, Integer>();
        for (var state : states) {
            int id = -1;
            for (var rule : rules.getOrDefault(name(state), List.of())) {
                if (rule.matches(state)) {
                    id = rule.id;
                    break;
                }
            }
            if (block != null && state == state.getBlock().defaultBlockState()) return id;
            votes.merge(id, 1, Integer::sum);
        }
        int best = -1, most = 0;
        for (var vote : votes.entrySet()) {
            if (vote.getValue() > most) {
                best = vote.getKey();
                most = vote.getValue();
            }
        }
        return best;
    }

    private static String name(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    }

    private record Users(Object models, Map<Identifier, List<BlockState>> bySprite) {}

    /** The same for every pack, until the game loads its models anew. */
    private static volatile Users known = new Users(null, Map.of());

    /** Which block states' models use each sprite. */
    static Map<Identifier, List<BlockState>> users() {
        var models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        var before = known;
        if (before.models == models) return before.bySprite;
        var users = new HashMap<Identifier, List<BlockState>>();
        var parts = new ArrayList<BlockStateModelPart>();
        var random = RandomSource.create(42L);
        for (var block : BuiltInRegistries.BLOCK) {
            for (var state : block.getStateDefinition().getPossibleStates()) {
                parts.clear();
                models.get(state).collectParts(random, parts);
                var sprites = new HashSet<Identifier>();
                for (var part : parts) {
                    for (var direction : Direction.values()) sprites(part.getQuads(direction), sprites);
                    sprites(part.getQuads(null), sprites);
                }
                for (var sprite : sprites) users.computeIfAbsent(sprite, key -> new ArrayList<>()).add(state);
            }
        }
        known = new Users(models, users);
        return users;
    }

    private static void sprites(List<BakedQuad> quads, Set<Identifier> sprites) {
        for (var quad : quads) sprites.add(quad.materialInfo().sprite().contents().name());
    }

    /** The block number for a sprite name such as {@code block/oak_log_top}, or -1. */
    static int idFor(String sprite, Map<String, Integer> ids) {
        String block = blockFor(sprite, ids);
        return block == null ? -1 : ids.get(block);
    }

    /** The block a sprite name such as {@code block/oak_log_top} belongs to, of those numbered, or null. */
    private static String blockFor(String sprite, Map<String, Integer> ids) {
        String name = sprite.substring(sprite.lastIndexOf('/') + 1);
        for (int step = 0; step < 8 && !name.isEmpty(); step++) {
            if (ids.containsKey(name)) {
                return name;
            }
            // Numbered growth stages and variants, such as wheat_stage7 or redstone_dust_line0.
            String trimmed = name.replaceAll("(_stage)?_?\\d+$", "");
            if (!trimmed.equals(name)) {
                name = trimmed;
                continue;
            }
            boolean stripped = false;
            for (String suffix : SUFFIXES) {
                if (name.endsWith(suffix) && name.length() > suffix.length()) {
                    name = name.substring(0, name.length() - suffix.length());
                    stripped = true;
                    break;
                }
            }
            if (!stripped) {
                break;
            }
        }
        // Plural plant names: "potatoes" from "potato", "carrots" from "carrot", "beetroots" from "beetroot".
        return ids.containsKey(name + "s") ? name + "s" : ids.containsKey(name + "es") ? name + "es" : null;
    }

    /**
     * The atlas pixels a sprite covers, as {x0, y0, x1, y1}: the image between its texture coordinates plus the
     * padding the atlas puts around it for mipmaps. {@code x} and {@code y} are the padded corner, so the image itself
     * starts one padding further in; texture coordinates point there, not at the corner.
     */
    static int[] area(int x, int y, float u0, float v0, float u1, float v1, int width, int height) {
        int imageX0 = Math.round(u0 * width);
        int imageY0 = Math.round(v0 * height);
        int padX = Math.max(0, imageX0 - x);
        int padY = Math.max(0, imageY0 - y);
        return new int[] {Math.max(0, imageX0 - padX), Math.max(0, imageY0 - padY),
            Math.min(width, Math.round(u1 * width) + padX), Math.min(height, Math.round(v1 * height) + padY)};
    }

    /**
     * The ARGB pixel ({@link NativeImage#setPixel} takes ARGB) holding a block number: red is its low byte, green
     * its high byte, and blue marks that the pixel has one.
     */
    static int pixelFor(int id) {
        return 0xff000000 | (id & 0xff) << 16 | ((id >> 8) & 0xff) << 8 | 0xff;
    }

    /**
     * Paints each sprite's block number into an image the size of the atlas: red and green hold the number,
     * blue marks pixels that have one.
     */
    static NativeImage build(TextureAtlas atlas, Map<String, Integer> ids, Map<String, List<Rule>> rules,
            Map<Identifier, List<BlockState>> users) {
        var accessor = (TextureAtlasAccessor) atlas;
        int width = Math.max(1, accessor.amethyst$width());
        int height = Math.max(1, accessor.amethyst$height());
        var image = new NativeImage(width, height, true);
        int matched = 0;
        for (var entry : accessor.amethyst$sprites().entrySet()) {
            int id = idFor(entry.getKey().getPath(), users.getOrDefault(entry.getKey(), List.of()), rules, ids);
            if (id < 0) {
                continue;
            }
            matched++;
            var sprite = entry.getValue();
            int pixel = pixelFor(id);
            int[] area = area(sprite.getX(), sprite.getY(), sprite.getU0(), sprite.getV0(), sprite.getU1(),
                sprite.getV1(), width, height);
            for (int y = area[1]; y < area[3]; y++) {
                for (int x = area[0]; x < area[2]; x++) {
                    image.setPixel(x, y, pixel);
                }
            }
        }
        LoggerFactory.getLogger("Amethyst Renderer").info(
            "Block numbers from the pack's block.properties cover {} of {} block textures", matched,
            accessor.amethyst$sprites().size());
        return image;
    }
}
