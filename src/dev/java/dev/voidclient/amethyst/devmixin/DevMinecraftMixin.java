package dev.voidclient.amethyst.devmixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.voidclient.amethyst.DevShots;
import dev.voidclient.amethyst.SlowFrames;
import net.minecraft.client.Minecraft;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class DevMinecraftMixin {
    @Inject(method = "tick", at = @At("HEAD"))
    private void amethyst$runScript(CallbackInfo callback) {
        DevShots.tick((Minecraft) (Object) this);
    }

    @ModifyReturnValue(method = "constructProfiler", at = @At("RETURN"))
    private ProfilerFiller amethyst$timeSections(ProfilerFiller original) {
        return SlowFrames.choose(original);
    }
}
