package dev.voidclient.amethyst.servermixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Gives the saved terrain import the same data upgrade that normal chunk loading uses. */
@Mixin(ChunkMap.class)
public interface ChunkMapAccessor {
    @Invoker("upgradeChunkTag")
    CompoundTag amethyst$upgradeChunkTag(CompoundTag tag);
}
