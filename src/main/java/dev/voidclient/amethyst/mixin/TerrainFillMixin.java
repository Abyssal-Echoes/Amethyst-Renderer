package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.voidclient.amethyst.worldgen.TerrainFill;
import net.minecraft.core.Holder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class TerrainFillMixin {
    @Shadow public abstract Holder<NoiseGeneratorSettings> generatorSettings();

    @WrapMethod(method = "doFill")
    private void amethyst$fill(NoiseChunk noise, ChunkAccess chunk, Operation<Void> original) {
        if (TerrainFill.supported(noise, chunk)) {
            TerrainFill.fill(noise, chunk, generatorSettings().value());
        } else {
            original.call(noise, chunk);
        }
    }
}
