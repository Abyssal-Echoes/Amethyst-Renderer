package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.HorizonRenderer;
import net.minecraft.client.Camera;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Moves the far clipping plane out to the edge of distant terrain. The game puts it at four times the render
 * distance, which would cut distant terrain off long before its edge.
 */
@Mixin(Camera.class)
abstract class CameraMixin {
    @Shadow private float depthFar;

    @Inject(method = "update", at = @At(value = "FIELD", target = "Lnet/minecraft/client/Camera;depthFar:F",
        opcode = Opcodes.PUTFIELD, shift = At.Shift.AFTER))
    private void amethyst$reachDistantTerrain(CallbackInfo callback) {
        depthFar = Math.max(depthFar, HorizonRenderer.depthFar());
    }
}
