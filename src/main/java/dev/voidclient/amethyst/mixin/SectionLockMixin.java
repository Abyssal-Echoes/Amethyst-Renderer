package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.voidclient.amethyst.FramePacing;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The render thread does not queue behind the threads that build sections. */
@Mixin(SectionRenderDispatcher.class)
abstract class SectionLockMixin {
    @WrapOperation(method = "lock", at = @At(value = "INVOKE",
        target = "Ljava/util/concurrent/locks/ReentrantLock;lock()V"))
    private void amethyst$lockSoon(ReentrantLock lock, Operation<Void> original) {
        FramePacing.lock(lock);
    }
}
