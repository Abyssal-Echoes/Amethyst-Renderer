package dev.voidclient.amethyst.devmixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.util.profiling.Profiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Shows how long the render thread waits for the threads that build sections. */
@Mixin(SectionRenderDispatcher.class)
abstract class DevSectionLockMixin {
    @Inject(method = "lock", at = @At("HEAD"))
    private void amethyst$waiting(CallbackInfo callback) {
        if (RenderSystem.isOnRenderThread()) Profiler.get().push("sectionLock");
    }

    @Inject(method = "lock", at = @At("RETURN"))
    private void amethyst$locked(CallbackInfo callback) {
        if (RenderSystem.isOnRenderThread()) Profiler.get().pop();
    }
}
