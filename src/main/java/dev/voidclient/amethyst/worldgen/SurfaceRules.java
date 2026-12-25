package dev.voidclient.amethyst.worldgen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;

/** Compile the ordered, unconditional part of a surface sequence once per distinct set of active Y rules. */
public final class SurfaceRules implements RuleEvaluator {
    private static final boolean DISABLED = Boolean.getBoolean("amethyst.vanillaSurfaceRules");

    public interface DensityCapture {
        DensityVolume amethyst$volume();
        void amethyst$watch(DensityFunction function);
        DensityBuffer amethyst$take();
    }

    private record Entry(RuleEvaluator original, int alwaysThrough, int neverFrom,
                         BlockRule constant, boolean[] oreLayers) {
        RuleEvaluator active(int y, int layer) {
            if (constant != null && y <= alwaysThrough) return constant;
            if (y >= neverFrom || (oreLayers != null && !oreLayers[layer])) return null;
            return original;
        }
    }

    private final int minY;
    private final RuleEvaluator[][] layers;
    private final RuleEvaluator[] fallback;

    public static boolean supported(MaterialRule rule, MaterialRuleContext context) {
        if (DISABLED || SharedConstants.DEBUG_ORE_VEINS || !(unwrap(rule) instanceof SequenceRule)) return false;
        DensityVolume volume = ((DensityCapture) (Object) context).amethyst$volume();
        return volume.sizeX() == 16 && volume.sizeZ() == 16 && volume.stepBlockX() == 1
            && volume.stepBlockZ() == 1 && volume.stepBlockY() == 1;
    }

    public static RuleEvaluator compile(MaterialRule rule, MaterialRuleContext context) {
        var entries = new ArrayList<Entry>();
        var capture = (DensityCapture) (Object) context;
        collect(unwrap(rule), context, capture, entries);
        return new SurfaceRules(entries, capture.amethyst$volume());
    }

    private SurfaceRules(List<Entry> entries, DensityVolume volume) {
        minY = volume.minBlockY();
        layers = new RuleEvaluator[volume.sizeY()][];
        fallback = new RuleEvaluator[entries.size()];
        for (int i = 0; i < entries.size(); i++) fallback[i] = entries.get(i).original();
        var pending = new RuleEvaluator[entries.size()];
        RuleEvaluator[] previous = fallback;
        for (int layer = 0; layer < layers.length; layer++) {
            int n = 0;
            for (int i = 0; i < entries.size(); i++) {
                RuleEvaluator active = entries.get(i).active(minY + layer, layer);
                if (active == null) continue;
                pending[n++] = active;
                if (active instanceof BlockRule) break;
            }
            if (!sameRules(previous, pending, n)) previous = Arrays.copyOf(pending, n);
            layers[layer] = previous;
        }
    }

    private static boolean sameRules(RuleEvaluator[] previous, RuleEvaluator[] pending, int count) {
        if (previous.length != count) return false;
        for (int i = 0; i < count; i++) {
            if (previous[i] != pending[i]) return false;
        }
        return true;
    }

    private static MaterialRule unwrap(MaterialRule rule) {
        while (rule instanceof MaterialRule.HolderHolder ref) rule = ref.holder().value();
        return rule;
    }

    private static void collect(MaterialRule rule, MaterialRuleContext context, DensityCapture capture,
                                List<Entry> entries) {
        if (rule instanceof SequenceRule sequence) {
            for (MaterialRule child : sequence.sequence()) collect(unwrap(child), context, capture, entries);
            return;
        }

        // Preserve the original compilation order, sampler setup and random factories. Never move a child
        // out from under its predicate. Conditions without a proof of their result still run in Minecraft.
        if (rule instanceof OreVeinRule ore) capture.amethyst$watch(ore.density());
        RuleEvaluator original = rule.compile(context);
        boolean[] oreLayers = null;
        if (rule instanceof OreVeinRule) {
            var density = capture.amethyst$take();
            if (density != null) oreLayers = oreLayers(density, capture.amethyst$volume());
        }
        if (rule instanceof ConditionRule condition) {
            MaterialCondition predicate = condition.ifTrue();
            while (predicate instanceof MaterialCondition.HolderHolder ref) predicate = ref.holder().value();
            if (predicate instanceof BiomeCondition biome && context.possibleBiomes() != null
                    && biome.biomes().stream().noneMatch(context.possibleBiomes()::contains)) return;
            if (predicate instanceof VerticalGradientCondition gradient && unwrap(condition.thenRun()) instanceof BlockRule block) {
                entries.add(new Entry(original, context.resolveAnchorY(gradient.trueAtAndBelow()),
                    context.resolveAnchorY(gradient.falseAtAndAbove()), block, null));
                return;
            }
        }
        entries.add(new Entry(original, Integer.MIN_VALUE, Integer.MAX_VALUE, null, oreLayers));
    }

    static boolean[] oreLayers(DensityBuffer density, DensityVolume volume) {
        int height = volume.sizeY();
        boolean[] present = new boolean[height];
        // DensityVolume stores Y contiguously. A vein can return a block only if its density passes
        // the original <= 0 rejection. Keep NaNs on the original path too.
        for (int base = 0; base < volume.size(); base += height) {
            for (int y = 0; y < height; y++) {
                if (!(density.get(base + y) <= 0.0f)) present[y] = true;
            }
        }
        return present;
    }

    @Override public BlockState tryApply(int x, int y, int z) {
        int layer = y - minY;
        // Eroded badlands may extend a column above the sampled volume.
        var rules = layer >= 0 && layer < layers.length ? layers[layer] : fallback;
        for (RuleEvaluator rule : rules) {
            BlockState result = rule.tryApply(x, y, z);
            if (result != null) return result;
        }
        return null;
    }
}
