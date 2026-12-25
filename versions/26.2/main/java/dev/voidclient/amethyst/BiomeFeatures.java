package dev.voidclient.amethyst;

import dev.voidclient.amethyst.TerrainBiomes.Forest;
import dev.voidclient.amethyst.TerrainBiomes.Tree;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.Weighted;
import net.minecraft.util.random.WeightedList;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.VegetationPatchFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.ReplaceSphereConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.CompositeFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.VegetationPatchConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.WeightedRandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.NoiseProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.SimpleStateProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.WeightedStateProvider;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.RarityFilter;

/** What the features of a biome make of its land: its trees and the blocks they put over the ground. */
final class BiomeFeatures {
    private BiomeFeatures() {}

    /**
     * What a biome's features turn blocks into nearly everywhere, after the surface rules: Terralith paints its white
     * mesa this way, with so many overlapping blobs that hardly any of the orange terracotta below is left.
     */
    static List<Paint> repainted(ChunkGenerator generator, Holder<Biome> biome) {
        var paints = new ArrayList<Paint>();
        for (var step : generator.getBiomeGenerationSettings(biome).features()) {
            for (var placed : step) {
                var features = placed.value().getFeatures().map(Holder::value).toList();
                long swaps = features.stream().filter(f -> f.config() instanceof ReplaceSphereConfiguration
                    || f.feature().getClass() == VegetationPatchFeature.class).count();
                if (swaps == 0) continue;
                double each = expected(placed.value()) / swaps;
                for (var feature : features) {
                    if (feature.feature().getClass() == VegetationPatchFeature.class) {
                        var patch = Patch.of((VegetationPatchConfiguration) feature.config());
                        if (patch != null && each * patch.side() * patch.side() / 256 >= 3) paints.add(patch);
                        continue;
                    }
                    if (!(feature.config() instanceof ReplaceSphereConfiguration blobs)) continue;
                    double radius = (blobs.radius().minInclusive() + blobs.radius().maxInclusive()) / 2.0;
                    // How often blobs cover a column of the chunk; three times leaves about one block in twenty.
                    if (each * Math.PI * radius * radius / 256 >= 3) {
                        var from = blobs.targetState.getBlock();
                        var to = blobs.replaceState;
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
        static Patch of(VegetationPatchConfiguration feature) {
            var ground = feature.groundState();
            // The others are random or look at the world around them.
            if (feature.surface() != CaveSurface.FLOOR
                    || !(ground instanceof SimpleStateProvider) && !(ground instanceof NoiseProvider)) {
                return null;
            }
            return new Patch(feature.replaceable(), ground, feature.xzRadius().minInclusive() + feature.xzRadius().maxInclusive() + 1);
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
        switch (placed.feature().value().config()) {
            case TreeConfiguration tree -> {
                int height = ((TrunkPlacer) tree.trunkPlacer).getBaseHeight();
                // A trunk this short belongs to a bush.
                if (height < 3) return;
                if (height >= 12) tall[0] += count;
                if (tree.foliageProvider instanceof SimpleStateProvider simple) {
                    add(BiomeFeatures.<BlockState>read(simple, "state"), count, stems);
                } else if (tree.foliageProvider instanceof WeightedStateProvider weighted) {
                    var leaves = BiomeFeatures.<WeightedList<BlockState>>read(weighted, "weightedList").unwrap();
                    double sum = leaves.stream().mapToInt(Weighted::weight).sum();
                    for (var leaf : leaves) add(leaf.value(), count * leaf.weight() / sum, stems);
                }
            }
            case RandomFeatureConfiguration selector -> {
                double left = count;
                for (var choice : selector.features()) {
                    collect(choice.feature().value(), left * choice.chance(), stems, tall);
                    left *= 1.0 - choice.chance();
                }
                collect(selector.defaultFeature().value(), left, stems, tall);
            }
            case CompositeFeatureConfiguration selector -> {
                for (var choice : selector.features()) {
                    collect(choice.value(), count / selector.features().size(), stems, tall);
                }
            }
            case WeightedRandomFeatureConfiguration selector -> {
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
            if (modifier instanceof CountPlacement c) count *= (BiomeFeatures.<IntProvider>read(c, "count").minInclusive()
                + BiomeFeatures.<IntProvider>read(c, "count").maxInclusive()) / 2.0;
            else if (modifier instanceof RarityFilter rarity) count /= BiomeFeatures.<Integer>read(rarity, "chance");
            // A random height rarely meets the ground.
            else if (modifier instanceof HeightRangePlacement) count /= 32;
        }
        return count;
    }

    /** A field the game has no accessor for; tests run without mixins. */
    @SuppressWarnings("unchecked")
    private static <T> T read(Object owner, String name) {
        try {
            var field = owner.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(owner);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read " + name + " of " + owner, error);
        }
    }
}
