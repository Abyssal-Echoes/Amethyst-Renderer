package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.voidclient.amethyst.FramePacing;
import java.util.Deque;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Applies the light of new chunks over several frames instead of ten or more chunks in one. */
@Mixin(ClientLevel.class)
abstract class ClientLightMixin {
    @Inject(method = "pollLightUpdates", at = @At("HEAD"))
    private void amethyst$beginLight(CallbackInfo callback) {
        FramePacing.beginLight();
    }

    // The game stops at the first null. A backlog of a thousand it still works through at once.
    @WrapOperation(method = "pollLightUpdates", at = @At(value = "INVOKE", target = "Ljava/util/Deque;poll()Ljava/lang/Object;"))
    private Object amethyst$spreadLight(Deque<?> updates, Operation<Object> original, @Local(ordinal = 0) int waiting) {
        return waiting < 1000 && FramePacing.lightDone() ? null : original.call(updates);
    }
}
