package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import dev.voidclient.amethyst.worldgen.ParallelGeneration;
import dev.voidclient.amethyst.worldgen.ScratchChunk;
import dev.voidclient.amethyst.worldgen.SurfaceColumn;
import dev.voidclient.amethyst.worldgen.SurfaceRules;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MaterialSystem.class)
abstract class MaterialSystemMixin {
    @WrapOperation(method = "buildSurface", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/levelgen/material/rule/MaterialRule;compile(Lnet/minecraft/world/level/levelgen/material/MaterialRuleContext;)Lnet/minecraft/world/level/levelgen/material/rule/RuleEvaluator;"))
    private RuleEvaluator amethyst$compile(MaterialRule rule, MaterialRuleContext context, Operation<RuleEvaluator> original,
            @Share("column") LocalRef<SurfaceColumn> ref) {
        if (ref.get() != null && SurfaceRules.supported(rule, context)) return SurfaceRules.compile(rule, context);
        return original.call(rule, context);
    }

    // A chunk for the distance is plain stone far below its ground.
    @ModifyExpressionValue(method = "buildSurface", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;minBlockY()I"))
    private int amethyst$lowestSampled(int minY, @Local(argsOnly = true) ChunkAccess chunk) {
        return ScratchChunk.bottom(chunk, minY);
    }

    @ModifyExpressionValue(method = "buildSurface", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/chunk/ChunkAccess;getMinY()I"))
    private int amethyst$lowestPainted(int minY, @Local(argsOnly = true) ChunkAccess chunk) {
        return ScratchChunk.bottom(chunk, minY);
    }

    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void amethyst$allocate(CallbackInfo ci, @Local(argsOnly = true) ChunkAccess chunk,
            @Share("column") LocalRef<SurfaceColumn> ref) {
        if (ParallelGeneration.terrainEnabled() && SurfaceColumn.supported(chunk)) ref.set(new SurfaceColumn(chunk));
    }

    @Inject(method = "buildSurface", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/levelgen/material/MaterialRuleContext;updateXZ(IIII)V"))
    private void amethyst$begin(CallbackInfo ci, @Local(ordinal = 0) BlockPos.MutableBlockPos pos,
            @Share("column") LocalRef<SurfaceColumn> ref) {
        if (ref.get() != null) ref.get().begin(pos);
    }

    @WrapOperation(method = "buildSurface", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/chunk/BlockColumn;getBlock(I)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState amethyst$read(BlockColumn column, int y, Operation<BlockState> original,
            @Share("column") LocalRef<SurfaceColumn> ref) {
        SurfaceColumn cache = ref.get();
        return cache == null ? original.call(column, y) : cache.read(y);
    }

    @WrapOperation(method = "buildSurface", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/chunk/BlockColumn;setBlock(ILnet/minecraft/world/level/block/state/BlockState;)V"))
    private void amethyst$write(BlockColumn column, int y, BlockState state, Operation<Void> original,
            @Share("column") LocalRef<SurfaceColumn> ref) {
        SurfaceColumn cache = ref.get();
        if (cache != null && cache.replaceBuried(y, state)) return;
        original.call(column, y, state);
        if (cache != null) cache.refreshHeights();
    }
}
