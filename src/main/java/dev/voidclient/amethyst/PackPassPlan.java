package dev.voidclient.amethyst;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Only pack-owned static overrides and size-dependent attachment flip decisions belong in these plans.
 * Current render targets, history, mip levels and frame uniforms are always resolved at draw time. */
final class PackPassPlan {
    private PackPassPlan() {}

    static <T> Map<String,T> overrides(List<String> names, Function<String,T> texture, Predicate<String> writtenBefore) {
        var result = new HashMap<String,T>();
        for (String name : names) {
            var value = texture.apply(name);
            if (value != null && !writtenBefore.test(name)) result.put(name, value);
        }
        return Map.copyOf(result);
    }

    static int flipMask(int[] targets, int[][] sizes, boolean prepare, String name,
                        Map<String,Boolean> forced, IntPredicate present) {
        if (sizes.length > Integer.SIZE) throw new IllegalStateException("Attachment mask exceeds 32 bits");
        var size = sizes[targets[0]];
        int mask = 0;
        for (int i = 0; i < targets.length; i++) {
            int target = targets[i];
            if ((!prepare || i == 0) && sizes[target][0] == size[0] && sizes[target][1] == size[1]) mask |= 1 << target;
        }
        if (!forced.isEmpty()) {
            for (int i = 0; i < sizes.length; i++) {
                Boolean set = forced.get(name + ".colortex" + i);
                if (set != null && present.test(i)) mask = set ? mask | (1 << i) : mask & ~(1 << i);
            }
        }
        return mask;
    }

    static void flip(int mask, int[] read) {
        while (mask != 0) {
            int target = Integer.numberOfTrailingZeros(mask);
            read[target] ^= 1;
            mask &= mask - 1;
        }
    }
}
