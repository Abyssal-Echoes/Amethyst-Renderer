package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.biome.Climate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Looks biomes up with one array for each thread. A new one each time was a tenth of all memory used while generating. */
@Mixin(targets = "net.minecraft.world.level.biome.Climate$RTree")
abstract class BiomeSearchMixin {
    @Unique private static final ThreadLocal<long[]> amethyst$PARAMETERS = ThreadLocal.withInitial(() -> new long[7]);

    @WrapOperation(method = "search", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/biome/Climate$TargetPoint;toParameterArray()[J"))
    private long[] amethyst$reuse(Climate.TargetPoint target, Operation<long[]> original) {
        var parameters = amethyst$PARAMETERS.get();
        parameters[0] = target.temperature();
        parameters[1] = target.humidity();
        parameters[2] = target.continentalness();
        parameters[3] = target.erosion();
        parameters[4] = target.depth();
        parameters[5] = target.weirdness();
        parameters[6] = 0L;
        return parameters;
    }
}
