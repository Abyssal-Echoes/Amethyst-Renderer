package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.HorizonRenderer;
import dev.voidclient.amethyst.MissingSection;
import dev.voidclient.amethyst.TerrainBatches;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A section at the edge of the loaded area is built while its neighbor chunk is not there yet, and the game reads
 * that chunk as air: water along the edge gets a wall, which stays until the neighbor arrives and the section is
 * built again. Under distant water that wall showed as a dark line along the edge of the loaded area while flying.
 * Blocks in a chunk that is not loaded read as the nearest block of the loaded area instead, so the edge is built
 * as it will most likely be.
 */
@Mixin(RenderSectionRegion.class)
abstract class RenderSectionRegionMixin {
    @Shadow @Final private int minSectionX;
    @Shadow @Final private int minSectionZ;

    @Shadow
    private SectionCopy getSection(int x, int y, int z) {
        throw new AssertionError();
    }

    @Inject(method = "getBlockState", at = @At("HEAD"), cancellable = true)
    private void amethyst$continueEdge(BlockPos pos, CallbackInfoReturnable<BlockState> callback) {
        var state = amethyst$edgeState(pos);
        if (state != null) callback.setReturnValue(state);
    }

    @Inject(method = "getFluidState", at = @At("HEAD"), cancellable = true)
    private void amethyst$continueEdgeFluid(BlockPos pos, CallbackInfoReturnable<FluidState> callback) {
        var state = amethyst$edgeState(pos);
        if (state != null) callback.setReturnValue(state.getFluidState());
    }

    /** The state standing in for a block of a chunk that is not loaded, or null for any other block. */
    @Unique
    private BlockState amethyst$edgeState(BlockPos pos) {
        // Without distant terrain past the edge, the walls are what closes the loaded area off.
        if (!TerrainBatches.isVulkan() || !HorizonRenderer.running()) return null;
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        int sectionY = y >> 4;
        if (!((MissingSection) getSection(x >> 4, sectionY, z >> 4)).amethyst$missing()) return null;
        // The built section is at the middle of the region and always loaded.
        int middleX = minSectionX + RenderSectionRegion.RADIUS;
        int middleZ = minSectionZ + RenderSectionRegion.RADIUS;
        int nearX = Math.clamp(x, middleX << 4, (middleX << 4) + 15);
        int nearZ = Math.clamp(z, middleZ << 4, (middleZ << 4) + 15);
        // Toward the loaded area on one axis if that lands in a loaded chunk, else on both.
        if (!((MissingSection) getSection(x >> 4, sectionY, nearZ >> 4)).amethyst$missing()) {
            nearX = x;
        } else if (!((MissingSection) getSection(nearX >> 4, sectionY, z >> 4)).amethyst$missing()) {
            nearZ = z;
        }
        return getSection(nearX >> 4, sectionY, nearZ >> 4).getBlockState(new BlockPos(nearX, y, nearZ));
    }
}
