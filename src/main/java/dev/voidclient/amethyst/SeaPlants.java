package dev.voidclient.amethyst;

import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Kelp on the distant sea floor. The game scatters it by a noise that is the same in every world, so its stands can be
 * shown where they are, or will be once the chunk is generated. A stalk is one upright strip in the middle of its
 * block: at that size more could not be told apart, and the detailed stalks would be a large part of all faces.
 */
final class SeaPlants {
    /** The coarsest level with plants. On coarser ones a stalk is thinner than a pixel. */
    static final int LEVELS = 2;
    private static final int COLOR = 0xa6dc78;
    private static final int TALLEST = 10;
    private static final double NOISE_SCALE = 80.0;

    /** How dense the kelp of a biome grows where the noise is highest, in tries per chunk. */
    static int density(String biome) {
        return switch (biome) {
            case "minecraft:ocean", "minecraft:deep_ocean", "minecraft:cold_ocean", "minecraft:deep_cold_ocean" -> 120;
            case "minecraft:lukewarm_ocean", "minecraft:deep_lukewarm_ocean" -> 80;
            default -> 0;
        };
    }

    /** The tries of the chunk last asked about: all of a chunk's columns share them. */
    private int chunkX = Integer.MIN_VALUE;
    private int chunkZ;
    private float noise;
    /** A plain white texture, which takes on the color of the plant. */
    private int tile;
    /** The plant's own texture, for the finest level, where its gaps can still be seen. */
    private int stalk;

    void textures() {
        tile = Math.max(0, LodModels.model(Block.getId(Blocks.SNOW_BLOCK.defaultBlockState())).tiles()[2]);
        stalk = Math.max(0, LodModels.model(Block.getId(Blocks.KELP_PLANT.defaultBlockState())).tiles()[2]);
    }

    /** How many blocks tall the kelp in a column of the world is, or 0. */
    int height(int x, int z, int density) {
        if (density == 0) return 0;
        if (x >> 4 != chunkX || z >> 4 != chunkZ) {
            chunkX = x >> 4;
            chunkZ = z >> 4;
            noise = Biome.BIOME_INFO_NOISE.get((chunkX << 4) / NOISE_SCALE, (chunkZ << 4) / NOISE_SCALE);
        }
        if (noise <= 0.0F) return 0;
        // Several tries may land in the same column.
        double part = 1.0 - Math.exp(-Math.ceil(noise * density) / 256.0);
        int random = ForestLod.hash(x, z, 0x6b656c70L);
        return (random & 0xffff) < part * 0x10000 ? 1 + (random >>> 16) % TALLEST : 0;
    }

    /** Whether a stalk shows its strip to this side; past the finest level one of the two crossing strips is enough. */
    static boolean faces(int x, int z, int direction) {
        return ((ForestLod.hash(x, z, 0x6b656c70L) >>> 30 & 1) == 0) == (direction < 4);
    }

    /** Writes a strip of {@code blocks} voxels from {@code y} up, seen from {@code direction}. */
    void strip(int[] quads, int at, int x, int y, int z, int direction, int blocks, int light, boolean detailed) {
        // Plants have no shaded sides, while the shader darkens the sides of everything.
        light = Math.min(15, light + 4);
        quads[at] = (detailed ? 1 << 30 : 0) | x | (y & 511) << 7 | z << 16 | direction << 23 | 8 << 26;
        quads[at + 1] = blocks - 1 << 7 | light << 16 | 1 << 24 | DistantMaterial.bits(DistantMaterial.LEAVES);
        quads[at + 2] = (detailed ? stalk : tile) | y >> 9 << 14;
        quads[at + 3] = detailed ? 0xffffff : COLOR;
    }
}
