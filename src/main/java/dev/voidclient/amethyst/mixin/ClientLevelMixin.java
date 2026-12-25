package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.HorizonRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    /** Keeps distant terrain up to date with what is built in loaded chunks. */
    @Inject(method = "setBlocksDirty", at = @At("HEAD"))
    private void amethyst$edited(BlockPos pos, BlockState before, BlockState after, CallbackInfo callback) {
        // Growing crops, flowing water and doors stay the same block.
        if (before.getBlock() != after.getBlock()) {
            HorizonRenderer.edited((ClientLevel) (Object) this, pos.getX() >> 4, pos.getZ() >> 4);
        }
    }
}
