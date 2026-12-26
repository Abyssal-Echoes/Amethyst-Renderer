package dev.voidclient.amethyst;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Reads biomes the way this version of the game keeps them. Also part of the server jar, so it may use no client code. */
final class SectionBiomes {
    private SectionBiomes() {}

    /** The biome of a cell of 4 blocks in a section. */
    static Holder<Biome> biome(LevelChunkSection section, int x, int y, int z) {
        return section.getNoiseBiome(x, y, z);
    }
}
