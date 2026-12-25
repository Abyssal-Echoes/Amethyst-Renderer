package dev.voidclient.amethyst;

import net.minecraft.world.level.levelgen.NoiseChunk;

/** What surface rules read noise with: this version's rules ask a chunk of the generator, which belongs to one thread. */
final class DensitySamplerSet {
    NoiseChunk chunk;
}
