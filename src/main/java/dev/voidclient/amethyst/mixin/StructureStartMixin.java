package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.util.RandomSource;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A structure spans many chunks, and some of its pieces remember what they placed (a mineshaft's spawner, a
 * temple's chests). With chunks decorating in parallel, one structure places into one chunk at a time.
 */
@Mixin(StructureStart.class)
abstract class StructureStartMixin {
    @WrapMethod(method = "placeInChunk")
    private void amethyst$placeOneChunkAtATime(WorldGenLevel level, StructureManager structureManager,
            ChunkGenerator generator, RandomSource random, BoundingBox chunkBB, ChunkPos chunkPos, Operation<Void> original) {
        synchronized (this) {
            original.call(level, structureManager, generator, random, chunkBB, chunkPos);
        }
    }
}
