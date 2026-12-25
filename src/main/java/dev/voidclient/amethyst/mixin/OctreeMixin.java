package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.Octree;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Makes the tree of visible sections as tall as the world. At render distances of 7 and less it spans only the
 * heights around the camera, and sections outside of it, see {@link SectionOcclusionGraphMixin}, would be culled wrongly.
 */
@Mixin(Octree.class)
abstract class OctreeMixin {
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/util/Mth;smallestEncompassingPowerOfTwo(I)I"))
    private int amethyst$spanWorldHeight(int size, @Local(ordinal = 1, argsOnly = true) int worldSections) {
        return Math.max(size, worldSections);
    }
}
