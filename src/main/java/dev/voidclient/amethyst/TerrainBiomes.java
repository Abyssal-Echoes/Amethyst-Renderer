package dev.voidclient.amethyst;

import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.Weighted;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.feature.RandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.ReplaceBlobsFeature;
import net.minecraft.world.level.levelgen.feature.SimpleRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.VegetationPatchFeature;
import net.minecraft.world.level.levelgen.feature.WeightedRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.NoiseProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.SimpleStateProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.WeightedStateProvider;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import org.slf4j.LoggerFactory;

/** World-specific surface palettes. Only the noise resolver runs on mesh workers, never chunk generation. */
record TerrainBiomes(long seed, Lookup lookup) {
    interface Lookup {
        Land at(int x, int y, int z);
    }

    static final int GRASS = 0, SOIL = 1, ROCK = 2, SAND = 3, SNOW = 4, WATER = 5, GRAVEL = 6,
        RED_SAND = 7, PODZOL = 8, MYCELIUM = 9, MUD = 10, GROUND_TYPES = 11;

    /** icebergs: bit 0 packed ice, bit 1 blue ice. kelp: see {@link SeaPlants#density}. snowBlocks: whether its snow is
     *  more than a layer on top of soil. biome: only for the surface freeze test; may be null. */
    record Land(int ground, Forest forest, int grass, int leaves, int water, int icebergs, int kelp,
            boolean snowBlocks, Biome biome) {
        Land(int ground, Forest forest, int grass, int leaves, int water) {
            this(ground, forest, grass, leaves, water, 0, 0, false, null);
        }

        /** Whether vanilla's top-layer freeze turns the water at this column into ice. */
        boolean frozen(int x, int z, int sea) {
            return biome != null && biome.getBaseTemperature() < 0.15f
                && biome.coldEnoughToSnow(new BlockPos(x, sea - 1, z), sea);
        }

        int surface(int depth) {
            if (depth <= 0) return ground;
            if (ground == ROCK || ground == MUD || ground == GRAVEL) return ground;
            return depth > 7 ? GRAVEL : SAND;
        }

        int horizon(boolean trees) {
            if (!trees || forest.cover < 30) return grass;
            int leaf = forest.main.horizon(leaves);
            int mix = forest.cover * 2;
            int rb = ((grass & 0xff00ff) * (256 - mix) + (leaf & 0xff00ff) * mix) >>> 8 & 0xff00ff;
            int g = ((grass & 0xff00) * (256 - mix) + (leaf & 0xff00) * mix) >>> 8 & 0xff00;
            return rb | g;
        }
    }

    static TerrainBiomes create(ChunkGenerator generator, RandomState state, long seed, LevelHeightAccessor level,
            RegistryAccess registries) {
        var source = generator.getBiomeSource();
        Rules rules = null;
        // One land per ground, so that equal places stay the same object.
        var palette = new IdentityHashMap<Biome, Land[]>();
        var mixed = new IdentityHashMap<Biome, Boolean>();
        for (var holder : source.possibleBiomes()) {
            var biome = holder.value();
            var name = holder.unwrapKey().map(k -> k.identifier()).orElse(null);
            boolean vanilla = name != null && name.getNamespace().equals("minecraft");
            int ground = vanilla ? ground(name.getPath()) : GRASS;
            boolean snowBlocks = vanilla && switch (name.getPath()) {
                case "snowy_slopes", "frozen_peaks", "jagged_peaks", "grove", "ice_spikes" -> true;
                default -> false;
            };
            if (!vanilla && generator instanceof NoiseBasedChunkGenerator noise) {
                try {
                    if (rules == null) rules = new Rules(noise, state, level, registries);
                    rules.repainted.put(biome, repainted(generator, holder));
                    var votes = rules.votes(holder);
                    ground = rules.common(holder, votes);
                    snowBlocks = votes[SNOW] > 8;
                    if (Arrays.stream(votes).filter(v -> v > 0).count() > 1) mixed.put(biome, true);
                } catch (RuntimeException error) {
                    LoggerFactory.getLogger("Amethyst Renderer").warn("Cannot find the ground of {}", name, error);
                }
            }
            Forest forest = Forest.NONE;
            int icebergs = 0;
            boolean custom = false;
            for (var step : generator.getBiomeGenerationSettings(holder).features()) {
                for (var placed : step) {
                    custom |= placed.unwrapKey().map(k -> !k.identifier().getNamespace().equals("minecraft")).orElse(true);
                    String feature = placed.unwrapKey().map(k -> k.identifier().getPath()).orElse("");
                    if (feature.equals("iceberg_packed")) icebergs |= 1;
                    else if (feature.equals("iceberg_blue")) icebergs |= 2;
                }
            }
            // A data pack may plant its own trees beside the game's, or change what the game's names stand for.
            if (custom) forest = trees(generator, holder);
            features: for (var step : generator.getBiomeGenerationSettings(holder).features()) {
                for (var placed : step) {
                    if (forest != Forest.NONE) break features;
                    var key = placed.unwrapKey();
                    if (key.isEmpty() || !key.get().identifier().getNamespace().equals("minecraft")) continue;
                    forest = vegetation(key.get().identifier().getPath());
                }
            }
            var lands = new Land[GROUND_TYPES + 1];
            for (int i = 0; i <= GROUND_TYPES; i++) {
                lands[i] = new Land(i == GROUND_TYPES ? ground : i, forest, biome.getGrassColor(0, 0) & 0xffffff,
                    biome.getFoliageColor() & 0xffffff, biome.getWaterColor() & 0xffffff, icebergs,
                    name == null ? 0 : SeaPlants.density(name.toString()), snowBlocks, biome);
            }
            palette.put(biome, lands);
        }
        long zoom = BiomeManager.obfuscateSeed(seed);
        // Vanilla's cached resolver has mutable noise state. Each worker needs its own instance.
        var managers = ThreadLocal.withInitial(() -> new BiomeManager(source.createCachingResolver(state), zoom));
        var places = rules;
        int sea = generator.getSeaLevel();
        return new TerrainBiomes(seed, (x, y, z) -> {
            var holder = managers.get().getBiome(x, y, z);
            var biome = holder.value();
            var lands = palette.get(biome);
            var usual = lands[GROUND_TYPES];
            if (y < sea || usual.ground == SNOW) return usual;
            var pos = new BlockPos(x, y + 1, z);
            if (biome.hasPrecipitation() && biome.coldEnoughToSnow(pos, sea)) return lands[SNOW];
            // Many biomes of data packs mix grass, stone and gravel in patches.
            return places != null && mixed.containsKey(biome) ? lands[places.at(holder, pos.below())] : usual;
        });
    }

    /** The ground of any biome, asked from the world's own surface rules, so biomes of data packs and mods are right too. */
    static final class Rules {
        private final RandomState state;
        private final MaterialRule rule;
        private final int sea;
        private final WorldGenerationContext generation;
        private final ProtoChunk chunk;
        private final DensitySampler surface;
        private final Map<Biome, List<Paint>> repainted = new IdentityHashMap<>();
        // Samplers with a cache belong to one thread.
        private final ThreadLocal<DensitySamplerSet> samplers;

        Rules(NoiseBasedChunkGenerator noise, RandomState state, LevelHeightAccessor level, RegistryAccess registries) {
            this.state = state;
            var settings = noise.generatorSettings().value();
            rule = settings.materialRule().value();
            sea = settings.seaLevel();
            samplers = ThreadLocal.withInitial(
                () -> state.samplersWithContext(SamplerContext.builder().enableCaches().build()));
            surface = state.getSampler(settings.noiseRouter().chunkSurfaceLevel());
            generation = new WorldGenerationContext(noise, level);
            // An empty chunk: only its flat height map is read, for the slope. Made now, as reading it would make it.
            chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, level, PalettedContainerFactory.create(registries), null);
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        }

        int at(Holder<Biome> biome, BlockPos block) {
            return state.surfaceSystem().topMaterial(rule, state, generation, pos -> biome, chunk, samplers.get(), block,
                false).map(top -> {
                    for (var paint : repainted.getOrDefault(biome.value(), List.of())) top = paint.over(top, block);
                    return ground(top);
                }).orElse(ROCK);
        }

        /** How often each ground was found in several places, tried because rules mix materials with noise. */
        int[] votes(Holder<Biome> biome) {
            var votes = new int[GROUND_TYPES];
            var context = SamplerContext.builder().enableCaches().build();
            for (int i = 0; i < 16; i++) {
                int x = (i & 3) * 1777 - 2600, z = (i >> 2) * 1999 - 2900;
                // On land, and above the level below which the rules no longer build a surface.
                votes[at(biome, new BlockPos(x, Math.max(sea + 12 + (i & 3) * 8,
                    Math.round(surface.sampleValue(context, x, 0, z)) + 16), z))]++;
            }
            return votes;
        }

        int common(Holder<Biome> biome, int[] votes) {
            int best = GRASS;
            for (int i = 0; i < GROUND_TYPES; i++) if (votes[i] > votes[best]) best = i;
            // Snow layers fall on whatever the rules built.
            return best != ROCK && biome.value().getBaseTemperature() < 0.15f && biome.value().hasPrecipitation() ? SNOW : best;
        }
    }

    static int ground(BlockState state) {
        var block = state.getBlock();
        if (block == Blocks.GRASS_BLOCK) return GRASS;
        if (block == Blocks.PODZOL) return PODZOL;
        if (block == Blocks.MYCELIUM) return MYCELIUM;
        if (block == Blocks.MUD || block == Blocks.MUDDY_MANGROVE_ROOTS) return MUD;
        if (block == Blocks.GRAVEL) return GRAVEL;
        if (block == Blocks.SNOW_BLOCK || block == Blocks.POWDER_SNOW || block == Blocks.SNOW
                || block == Blocks.PACKED_ICE) return SNOW;
        String name = BuiltInRegistries.BLOCK.getKey(block).getPath();
        if (name.equals("white_terracotta") || name.equals("light_gray_terracotta")) return SAND;
        if (name.contains("red_sand") || name.endsWith("terracotta")) return RED_SAND;
        if (name.contains("sand") && !name.startsWith("soul")) return SAND;
        return name.contains("dirt") || name.equals("soul_soil") ? SOIL : ROCK;
    }

    /**
     * What a biome's features turn blocks into nearly everywhere, after the surface rules: Terralith paints its white
     * mesa this way, with so many overlapping blobs that hardly any of the orange terracotta below is left.
     */
    static List<Paint> repainted(ChunkGenerator generator, Holder<Biome> biome) {
        var paints = new ArrayList<Paint>();
        for (var step : generator.getBiomeGenerationSettings(biome).features()) {
            for (var placed : step) {
                var features = placed.value().getFeatures().map(Holder::value).toList();
                long swaps = features.stream().filter(f -> f instanceof ReplaceBlobsFeature
                    || f.getClass() == VegetationPatchFeature.class).count();
                if (swaps == 0) continue;
                double each = expected(placed.value()) / swaps;
                for (var feature : features) {
                    if (feature.getClass() == VegetationPatchFeature.class) {
                        var patch = Patch.of((VegetationPatchFeature) feature);
                        if (patch != null && each * patch.side() * patch.side() / 256 >= 3) paints.add(patch);
                        continue;
                    }
                    if (!(feature instanceof ReplaceBlobsFeature blobs)) continue;
                    double radius = (blobs.radius().minInclusive() + blobs.radius().maxInclusive()) / 2.0;
                    // How often blobs cover a column of the chunk; three times leaves about one block in twenty.
                    if (each * Math.PI * radius * radius / 256 >= 3) {
                        var from = blobs.targetState().getBlock();
                        var to = blobs.replaceState();
                        paints.add((top, at) -> top.is(from) ? to : top);
                    }
                }
            }
        }
        return paints;
    }

    /** What a feature makes of the topmost block at a place. */
    interface Paint {
        BlockState over(BlockState top, BlockPos at);
    }

    /**
     * Patches of ground whose blocks follow from the place alone: Terralith's ashen savanna is gravel covered this way
     * with grass, coarse dirt and basalt.
     */
    private record Patch(HolderSet<Block> replaceable, BlockStateProvider ground, double side) implements Paint {
        static Patch of(VegetationPatchFeature feature) {
            try {
                // The game has no accessors for these, and tests run without mixins.
                var lookup = MethodHandles.privateLookupIn(VegetationPatchFeature.class, MethodHandles.lookup());
                if (lookup.findVarHandle(VegetationPatchFeature.class, "surface", CaveSurface.class).get(feature)
                        != CaveSurface.FLOOR) return null;
                var state = (Holder<?>) lookup.findVarHandle(VegetationPatchFeature.class, "groundState", Holder.class)
                    .get(feature);
                // The others are random or look at the world around them.
                if (!(state.value() instanceof SimpleStateProvider) && !(state.value() instanceof NoiseProvider)) return null;
                var radius = (IntProvider) lookup.findVarHandle(VegetationPatchFeature.class, "xzRadius", IntProvider.class)
                    .get(feature);
                @SuppressWarnings("unchecked")
                var blocks = (HolderSet<Block>) lookup.findVarHandle(VegetationPatchFeature.class, "replaceable",
                    HolderSet.class).get(feature);
                return new Patch(blocks, (BlockStateProvider) state.value(),
                    radius.minInclusive() + radius.maxInclusive() + 1);
            } catch (ReflectiveOperationException error) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Cannot read a ground patch", error);
                return null;
            }
        }

        @Override
        public BlockState over(BlockState top, BlockPos at) {
            return top.is(replaceable) ? ground.getState(null, RandomSource.create(at.asLong()), at) : top;
        }
    }

    /** The forest that a biome's own tree features make, from their leaves and how many there are. */
    static Forest trees(ChunkGenerator generator, Holder<Biome> biome) {
        var stems = new EnumMap<Tree, Double>(Tree.class);
        double[] tall = new double[1];
        for (var step : generator.getBiomeGenerationSettings(biome).features()) {
            for (var placed : step) collect(placed.value(), 1.0, stems, tall);
        }
        double total = stems.values().stream().mapToDouble(Double::doubleValue).sum();
        return total < 0.02 ? Forest.NONE : new Forest(stems, total, tall[0] / total);
    }

    /** Adds up the trees a feature is expected to plant in a chunk, and those that grow into giants. */
    private static void collect(PlacedFeature placed, double times, Map<Tree, Double> stems, double[] tall) {
        double count = times * expected(placed);
        switch (placed.feature().value()) {
            case TreeFeature tree -> {
                int height = tree.trunkPlacer().getBaseHeight();
                // A trunk this short belongs to a bush.
                if (height < 3) return;
                if (height >= 12) tall[0] += count;
                if (tree.foliageProvider().value() instanceof SimpleStateProvider simple) {
                    add(simple.state(), count, stems);
                } else if (tree.foliageProvider().value() instanceof WeightedStateProvider weighted) {
                    var leaves = weighted.weightedList().unwrap();
                    double sum = leaves.stream().mapToInt(Weighted::weight).sum();
                    for (var leaf : leaves) add(leaf.value(), count * leaf.weight() / sum, stems);
                }
            }
            case RandomSelectorFeature selector -> {
                double left = count;
                for (var choice : selector.features()) {
                    collect(choice.feature().value(), left * choice.chance(), stems, tall);
                    left *= 1.0 - choice.chance();
                }
                collect(selector.defaultFeature().value(), left, stems, tall);
            }
            case SimpleRandomSelectorFeature selector -> {
                for (var choice : selector.features()) {
                    collect(choice.value(), count / selector.features().size(), stems, tall);
                }
            }
            case WeightedRandomSelectorFeature selector -> {
                var choices = selector.features().unwrap();
                double sum = choices.stream().mapToInt(Weighted::weight).sum();
                for (var choice : choices) collect(choice.value().value(), count * choice.weight() / sum, stems, tall);
            }
            default -> { }
        }
    }

    private static void add(BlockState leaves, double count, Map<Tree, Double> stems) {
        String name = BuiltInRegistries.BLOCK.getKey(leaves.getBlock()).getPath();
        if (!name.endsWith("leaves")) return;
        stems.merge(switch (name) {
            case "spruce_leaves" -> Tree.SPRUCE;
            case "birch_leaves" -> Tree.BIRCH;
            case "jungle_leaves" -> Tree.JUNGLE;
            case "acacia_leaves" -> Tree.ACACIA;
            case "cherry_leaves" -> Tree.CHERRY;
            case "mangrove_leaves" -> Tree.MANGROVE;
            case "dark_oak_leaves" -> Tree.DARK_OAK;
            case "pale_oak_leaves" -> Tree.PALE_OAK;
            case "red_poplar_leaves" -> Tree.RED_POPLAR;
            case "orange_poplar_leaves" -> Tree.ORANGE_POPLAR;
            case "yellow_poplar_leaves" -> Tree.YELLOW_POPLAR;
            default -> Tree.OAK;
        }, count, Double::sum);
    }

    /** Roughly how many times a chunk tries to place this on the ground. */
    private static double expected(PlacedFeature feature) {
        double count = 1;
        for (var modifier : feature.placement()) {
            if (modifier instanceof CountPlacement c) count *= (c.count().minInclusive() + c.count().maxInclusive()) / 2.0;
            else if (modifier instanceof RarityFilter rarity) count /= rarity.chance();
            // A random height rarely meets the ground.
            else if (modifier instanceof HeightRangePlacement) count /= 32;
        }
        return count;
    }

    static int ground(String biome) {
        return switch (biome) {
            case "beach", "desert", "warm_ocean" -> SAND;
            case "badlands", "eroded_badlands" -> RED_SAND;
            case "stony_shore", "stony_peaks" -> ROCK;
            case "windswept_gravelly_hills" -> GRAVEL;
            case "snowy_plains", "snowy_slopes", "snowy_beach", "snowy_taiga", "frozen_peaks",
                "jagged_peaks", "ice_spikes", "grove", "frozen_river", "frozen_ocean", "deep_frozen_ocean" -> SNOW;
            case "old_growth_pine_taiga", "old_growth_spruce_taiga" -> PODZOL;
            case "mushroom_fields" -> MYCELIUM;
            case "mangrove_swamp" -> MUD;
            default -> GRASS;
        };
    }

    // Use the generator's placed feature list so e.g. a treeless data pack biome stays treeless.
    static Forest vegetation(String feature) {
        return switch (feature) {
            case "dark_forest_vegetation" -> Forest.DARK;
            case "pale_garden_vegetation" -> Forest.PALE;
            case "trees_dappled_forest" -> Forest.POPLAR;
            case "trees_birch_and_oak_leaf_litter", "trees_birch_and_oak" -> Forest.MIXED;
            case "trees_flower_forest" -> Forest.FLOWER;
            case "trees_birch" -> Forest.BIRCH;
            case "birch_tall" -> Forest.TALL_BIRCH;
            case "trees_cherry" -> Forest.CHERRY;
            case "trees_grove", "trees_taiga" -> Forest.TAIGA;
            case "trees_old_growth_pine_taiga", "trees_old_growth_spruce_taiga" -> Forest.OLD_GROWTH;
            case "trees_windswept_forest" -> Forest.WINDSWEPT;
            case "trees_snowy", "trees_windswept_hills" -> Forest.SNOWY;
            case "trees_savanna", "trees_windswept_savanna" -> Forest.SAVANNA;
            case "trees_sparse_jungle" -> Forest.SPARSE;
            case "trees_jungle", "bamboo_vegetation" -> Forest.JUNGLE;
            case "trees_swamp" -> Forest.SWAMP;
            case "trees_mangrove" -> Forest.MANGROVE;
            case "trees_plains", "trees_meadow" -> Forest.PLAINS;
            case "trees_badlands" -> Forest.BADLANDS;
            case "mushroom_island_vegetation" -> Forest.MUSHROOM;
            default -> Forest.NONE;
        };
    }

    enum Tree {
        OAK, DARK_OAK, BIRCH, SPRUCE, PALE_OAK, JUNGLE, ACACIA, CHERRY, MANGROVE,
        RED_POPLAR, ORANGE_POPLAR, YELLOW_POPLAR, RED_CAP, BROWN_CAP;

        int tint(int foliage) {
            return switch (this) {
                case BIRCH -> FoliageColor.FOLIAGE_BIRCH & 0xffffff;
                case SPRUCE -> FoliageColor.FOLIAGE_EVERGREEN & 0xffffff;
                case CHERRY, RED_POPLAR, ORANGE_POPLAR, YELLOW_POPLAR, RED_CAP, BROWN_CAP -> 0xffffff;
                default -> foliage;
            };
        }

        int horizon(int foliage) {
            return switch (this) {
                case CHERRY -> 0xe9a6bd;
                case ORANGE_POPLAR -> 0xc97432;
                case DARK_OAK -> Colors.shade(foliage, 182) & 0xffffff;
                default -> tint(foliage);
            };
        }
    }

    /** Which trees grow in a biome, how many, and how much of the ground they cover. */
    static final class Forest {
        // Approximate successful stems per chunk and percentage of canopy seen from above.
        // Vanilla placement attempts can fail or overlap, especially in dark forest and jungle.
        static final Forest NONE = new Forest(Tree.OAK, 0, 0), DARK = new Forest(Tree.DARK_OAK, 9, 82),
            PALE = new Forest(Tree.PALE_OAK, 9, 82), MIXED = new Forest(Tree.OAK, 7, 57),
            FLOWER = new Forest(Tree.OAK, 4, 38), BIRCH = new Forest(Tree.BIRCH, 7, 51),
            TALL_BIRCH = new Forest(Tree.BIRCH, 7, 51), POPLAR = new Forest(Tree.ORANGE_POPLAR, 5, 43),
            TAIGA = new Forest(Tree.SPRUCE, 7, 60), OLD_GROWTH = new Forest(Tree.SPRUCE, 6, 73),
            WINDSWEPT = new Forest(Tree.SPRUCE, 3, 32), SNOWY = new Forest(Tree.SPRUCE, .1, 1),
            SAVANNA = new Forest(Tree.ACACIA, 1, 14), SPARSE = new Forest(Tree.JUNGLE, 2, 16),
            JUNGLE = new Forest(Tree.JUNGLE, 9, 74), CHERRY = new Forest(Tree.CHERRY, 6, 80),
            MANGROVE = new Forest(Tree.MANGROVE, 9, 87), SWAMP = new Forest(Tree.OAK, 2, 28),
            PLAINS = new Forest(Tree.OAK, .05, 0), BADLANDS = new Forest(Tree.OAK, 3, 33),
            MUSHROOM = new Forest(Tree.BROWN_CAP, 1, 13);

        final Tree main;
        final int threshold, cover;
        /** Of 128 trees, how many are giants. */
        final int giants;
        /** The kinds of trees and, for each, the roll below which it is chosen; null for the game's own forests. */
        private final Tree[] kinds;
        private final int[] rolls;

        private Forest(Tree main, double stems, int cover) {
            this.main = main;
            this.threshold = (int) Math.round(stems * 256);
            this.cover = cover;
            giants = main == Tree.SPRUCE && cover == 73 ? 64 : main == Tree.JUNGLE && cover == 74 ? 32 : 0;
            kinds = null;
            rolls = null;
        }

        /** A forest of trees that were counted in the biome's features, about two thirds of which find a place. */
        Forest(Map<Tree, Double> stems, double total, double giant) {
            main = Collections.max(stems.entrySet(), Map.Entry.comparingByValue()).getKey();
            double grown = Math.min(9.0, total * 0.7);
            threshold = (int) Math.round(grown * 256);
            cover = (int) Math.min(87, grown * 9);
            giants = (int) Math.min(64, giant * 128);
            kinds = stems.keySet().toArray(Tree[]::new);
            rolls = new int[kinds.length];
            double sum = 0;
            for (int i = 0; i < kinds.length; i++) {
                sum += stems.get(kinds[i]);
                rolls[i] = (int) Math.ceil(sum * 100 / total);
            }
        }

        Tree choose(int roll) {
            if (kinds != null) {
                for (int i = 0; i < kinds.length; i++) if (roll < rolls[i]) return kinds[i];
                return main;
            }
            if (this == DARK) {
                return roll < 3 ? Tree.BROWN_CAP : roll < 8 ? Tree.RED_CAP : roll < 70 ? Tree.DARK_OAK
                    : roll < 76 ? Tree.BIRCH : Tree.OAK;
            }
            if (this == MIXED || this == FLOWER) return roll < 20 ? Tree.BIRCH : Tree.OAK;
            if (this == POPLAR) {
                return roll < 36 ? Tree.RED_POPLAR : roll < 79 ? Tree.ORANGE_POPLAR
                    : roll < 95 ? Tree.YELLOW_POPLAR : Tree.SPRUCE;
            }
            if (this == SAVANNA) return roll < 80 ? Tree.ACACIA : Tree.OAK;
            if (this == WINDSWEPT) return roll < 67 ? Tree.SPRUCE : Tree.OAK;
            if (this == MUSHROOM) return roll < 50 ? Tree.RED_CAP : Tree.BROWN_CAP;
            return main;
        }
    }
}
