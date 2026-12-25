package dev.voidclient.amethyst;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

// Shader pack/DH material IDs, not Minecraft block IDs. Bits 26..29 of the in-memory
// quad metadata were reserved; all dimensions, light and tint stay in their original bits.
final class DistantMaterial {
    static final int UNKNOWN=0, LEAVES=1, STONE=2, WOOD=3, DIRT=5, LAVA=6, SNOW=8, SAND=9, WATER=12, GRASS=13;
    private DistantMaterial() {}

    static int bits(int material) { return (material & 15) << 26; }

    static int surface(int ground) {
        return switch (ground) {
            case TerrainBiomes.GRASS, TerrainBiomes.PODZOL, TerrainBiomes.MYCELIUM -> GRASS;
            case TerrainBiomes.SOIL, TerrainBiomes.GRAVEL, TerrainBiomes.MUD -> DIRT;
            case TerrainBiomes.ROCK -> STONE;
            case TerrainBiomes.SAND, TerrainBiomes.RED_SAND -> SAND;
            case TerrainBiomes.SNOW -> SNOW;
            case TerrainBiomes.WATER -> WATER;
            default -> UNKNOWN;
        };
    }

    // Only classify a known block with an unambiguous counterpart. Remaining block
    // models use the prior fallback; custom/modded registry names are not guessed.
    static int block(BlockState state) {
        var b = state.getBlock();
        if (b == Blocks.WATER) return WATER;
        if (b == Blocks.LAVA) return LAVA;
        if (state.is(BlockTags.LEAVES)) return LEAVES;
        if (state.is(BlockTags.LOGS)) return WOOD;
        if (state.is(BlockTags.SAND)) return SAND;
        if (b == Blocks.SNOW || b == Blocks.SNOW_BLOCK
                || b == Blocks.POWDER_SNOW) return SNOW;
        if (b == Blocks.GRASS_BLOCK || b == Blocks.PODZOL
                || b == Blocks.MYCELIUM) return GRASS;
        if (b == Blocks.DIRT || b == Blocks.GRAVEL
                || b == Blocks.MUD) return DIRT;
        return UNKNOWN;
    }
}
