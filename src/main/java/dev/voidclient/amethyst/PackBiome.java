package dev.voidclient.amethyst;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;

/**
 * The biome the player is in, as packs know it from Iris: {@code biome}, {@code biome_category},
 * {@code biome_precipitation}, {@code temperature} and {@code rainfall}. Photon makes its weather from them.
 */
record PackBiome(int id, int category, int precipitation, float temperature, float rainfall) {
    static final PackBiome NONE = new PackBiome(-1, 0, 0, 0.8F, 0.4F);
    /** The names after CAT_, in the order of their numbers. */
    private static final String[] CATEGORIES = {"NONE", "TAIGA", "EXTREME_HILLS", "JUNGLE", "MESA", "PLAINS", "SAVANNA",
        "ICY", "THE_END", "BEACH", "FOREST", "OCEAN", "DESERT", "RIVER", "SWAMP", "MUSHROOM", "NETHER", "MOUNTAIN",
        "UNDERGROUND"};
    private static final Map<Biome, Float> RAINFALL = new WeakHashMap<>();

    static PackBiome at(ClientLevel level, BlockPos position) {
        var holder = level.getBiome(position);
        var biome = holder.value();
        int precipitation = switch (biome.getPrecipitationAt(position, level.getSeaLevel())) {
            case NONE -> 0;
            case RAIN -> 1;
            case SNOW -> 2;
        };
        return new PackBiome(holder.unwrapKey().map(key -> number(key.identifier().getPath())).orElse(-1),
            number(CATEGORIES, category(holder)), precipitation, biome.getBaseTemperature(),
            RAINFALL.computeIfAbsent(biome, key -> rainfall(level, key)));
    }

    /**
     * A biome's number, the same for its constant {@code BIOME_NAME} in a pack: only compared, so any that differ will
     * do. Small enough to be exact as a float.
     */
    static int number(String path) {
        return path.toLowerCase(java.util.Locale.ROOT).hashCode() & 0x7fffff;
    }

    /** The value of a constant in a pack's shaders.properties, or null when the name is none of these. */
    static Integer constant(String name) {
        if (name.startsWith("BIOME_")) return number(name.substring(6));
        if (name.startsWith("CAT_")) return number(CATEGORIES, name.substring(4));
        return switch (name) {
            case "PPT_NONE" -> 0;
            case "PPT_RAIN" -> 1;
            case "PPT_SNOW" -> 2;
            default -> null;
        };
    }

    private static int number(String[] names, String name) {
        for (int i = 0; i < names.length; i++) if (names[i].equals(name)) return i;
        return -1000;
    }

    /** The game has no categories any more; its tags say nearly the same. */
    private static String category(Holder<Biome> biome) {
        if (biome.is(BiomeTags.IS_NETHER)) return "NETHER";
        if (biome.is(BiomeTags.IS_END)) return "THE_END";
        if (biome.is(BiomeTags.WITHOUT_WANDERING_TRADER_SPAWNS)) return "NONE";
        if (biome.is(BiomeTags.HAS_VILLAGE_SNOWY)) return "ICY";
        if (biome.is(BiomeTags.IS_HILL)) return "EXTREME_HILLS";
        if (biome.is(BiomeTags.IS_TAIGA)) return "TAIGA";
        if (biome.is(BiomeTags.IS_OCEAN)) return "OCEAN";
        if (biome.is(BiomeTags.IS_JUNGLE)) return "JUNGLE";
        if (biome.is(BiomeTags.IS_FOREST)) return "FOREST";
        if (biome.is(BiomeTags.IS_BADLANDS)) return "MESA";
        if (biome.is(BiomeTags.IS_SAVANNA)) return "SAVANNA";
        if (biome.is(BiomeTags.IS_BEACH)) return "BEACH";
        if (biome.is(BiomeTags.HAS_DESERT_PYRAMID)) return "DESERT";
        if (biome.is(BiomeTags.IS_RIVER)) return "RIVER";
        if (biome.is(BiomeTags.ALLOWS_SURFACE_SLIME_SPAWNS)) return "SWAMP";
        if (biome.is(BiomeTags.WITHOUT_ZOMBIE_SIEGES)) return "MUSHROOM";
        if (biome.is(BiomeTags.IS_MOUNTAIN)) return "MOUNTAIN";
        return "PLAINS";
    }

    /** The game keeps this to itself, but sends it with the biome. */
    private static float rainfall(ClientLevel level, Biome biome) {
        try {
            return Biome.NETWORK_CODEC.encodeStart(level.registryAccess().createSerializationContext(JsonOps.INSTANCE), biome)
                .result().filter(JsonObject.class::isInstance).map(json -> json.getAsJsonObject().get("downfall").getAsFloat())
                .orElse(NONE.rainfall);
        } catch (RuntimeException exception) {
            return NONE.rainfall;
        }
    }
}
