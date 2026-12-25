package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The game lays out structures on one thread, and some rely on it: strongholds are put together in static fields.
 * Chunks made for the distance are laid out on threads of their own, so they and the game take turns.
 */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorMixin {
    @Unique private static final Object amethyst$LAYOUT = new Object();

    @WrapMethod(method = "createStructures")
    private void amethyst$layOutOneAtATime(RegistryAccess registries, ChunkGeneratorStructureState state,
            StructureManager manager, ChunkAccess chunk, StructureTemplateManager templates, ResourceKey<Level> dimension,
            Operation<Void> original) {
        synchronized (amethyst$LAYOUT) {
            original.call(registries, state, manager, chunk, templates, dimension);
        }
    }
}
