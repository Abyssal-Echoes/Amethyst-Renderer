package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.MissingSection;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SectionCopy.class)
abstract class SectionCopyMixin implements MissingSection {
    @Unique private boolean amethyst$missing;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void amethyst$markMissing(LevelChunk chunk, int index, CallbackInfo callback) {
        amethyst$missing = chunk instanceof EmptyLevelChunk;
    }

    @Override
    public boolean amethyst$missing() {
        return amethyst$missing;
    }
}
