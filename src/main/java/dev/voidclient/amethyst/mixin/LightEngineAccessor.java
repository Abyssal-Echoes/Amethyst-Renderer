package dev.voidclient.amethyst.mixin;

import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(LightEngine.class)
public interface LightEngineAccessor {
    @Accessor("blockNodesToCheck") LongOpenHashSet amethyst$checks();
    @Accessor("decreaseQueue") LongArrayFIFOQueue amethyst$decreases();
    @Accessor("increaseQueue") LongArrayFIFOQueue amethyst$increases();
    @Invoker("propagateIncreases") int amethyst$propagate();
}
