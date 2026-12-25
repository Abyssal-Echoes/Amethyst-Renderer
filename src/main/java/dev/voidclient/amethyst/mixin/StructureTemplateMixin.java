package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.worldgen.ScratchGeneration;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Villagers and cats are not seen in the distance, and getting them ready to spawn looks at the world around them. */
@Mixin(StructureTemplate.class)
abstract class StructureTemplateMixin {
    @Inject(method = "placeEntities", at = @At("HEAD"), cancellable = true)
    private void amethyst$leaveOutEntities(ServerLevelAccessor level, BlockPos position, Mirror mirror, Rotation rotation,
            BlockPos pivot, BoundingBox box, boolean finalize, ProblemReporter problems, CallbackInfo callback) {
        if (ScratchGeneration.onThisThread()) callback.cancel();
    }
}
