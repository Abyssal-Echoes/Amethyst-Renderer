package dev.voidclient.amethyst.worldgen;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

/** Column fill for vanilla noise aquifers. Called inside the generator's existing section locks. */
public final class TerrainFill {
    private static final boolean DISABLED = Boolean.getBoolean("amethyst.vanillaFill");

    public interface FluidResolver {
        BlockState amethyst$resolve(int x, int y, int z, float density);
    }

    private TerrainFill() {}

    public static boolean supported(NoiseChunk noise, ChunkAccess chunk) {
        if (DISABLED || !ParallelGeneration.terrainEnabled() || SharedConstants.DEBUG_AQUIFERS
                || !ScratchChunk.plain(chunk) || chunk.getPersistedStatus() != ChunkStatus.BIOMES
                || noise.aquifer().getClass() != Aquifer.NoiseBasedAquifer.class) return false;
        var grid = noise.volume();
        return grid.sizeX() == 16 && grid.sizeZ() == 16 && grid.stepBlockX() == 1 && grid.stepBlockY() == 1
            && grid.stepBlockZ() == 1 && grid.minBlockY() >= chunk.getMinY() && grid.maxBlockY() <= chunk.getMaxY();
    }

    /** How far below the lowest estimate of the ground a chunk for the distance still gets its caves, in blocks. */
    private static final int DEPTH = 24;
    /** The ground of every column must lie at least this far above the plain stone. */
    private static final int MARGIN = 8;

    public static void fill(NoiseChunk noise, ChunkAccess chunk, NoiseGeneratorSettings settings) {
        var grid = noise.volume();
        int bottom = chunk instanceof ScratchChunk ? plainBelow(noise, settings) : grid.minBlockY();
        if (bottom <= grid.minBlockY()) {
            fill(noise, chunk, settings, grid);
            return;
        }
        fill(noise, chunk, settings, part(grid, bottom, grid.maxBlockY()));
        var floor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        for (int column = 0; column < 256; column++) {
            if (floor.getFirstAvailable(column & 15, column >>> 4) < bottom + MARGIN) {
                fill(noise, chunk, settings, part(grid, grid.minBlockY(), bottom - 1));
                return;
            }
        }
        ((ScratchChunk) chunk).plainBelow(bottom, settings.defaultBlock());
    }

    private static DensityVolume part(DensityVolume grid, int minY, int maxY) {
        return new DensityVolume(grid.sizeX(), maxY - minY + 1, grid.sizeZ(), grid.minBlockX(), minY, grid.minBlockZ());
    }

    /** A height at the bottom of a section, well below the ground of the chunk. */
    private static int plainBelow(NoiseChunk noise, NoiseGeneratorSettings settings) {
        var grid = noise.volume();
        float lowest = settings.seaLevel();
        for (int i = 0; i < 9; i++) {
            lowest = Math.min(lowest, noise.cachingSamplers().sampleValue(settings.noiseRouter().chunkSurfaceLevel(),
                grid.minBlockX() + i % 3 * 8, 0, grid.minBlockZ() + i / 3 * 8));
        }
        return (int) Math.floor(lowest - DEPTH) & ~15;
    }

    private static void fill(NoiseChunk noise, ChunkAccess chunk, NoiseGeneratorSettings settings, DensityVolume grid) {
        var aquifer = noise.aquifer();
        var fluids = (FluidResolver) aquifer;
        var floor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        var surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        var sampler = noise.cachingSamplers().get(settings.noiseRouter().finalDensity());
        var solid = settings.defaultBlock();
        var air = Blocks.AIR.defaultBlockState();
        var cursor = new BlockPos.MutableBlockPos();
        int bottom = grid.minBlockY();

        // The density buffer stores a complete column contiguously, Y first, then X, then Z. Keep the
        // exact top-down write order used for palettes and for the per-section fluid processing lists.
        try (var densities = sampler.sampleVolume(grid)) {
            for (int column = 0; column < 256; column++) {
                int x = column & 15, z = column >>> 4;
                int worldX = grid.minBlockX() + x, worldZ = grid.minBlockZ() + z;
                int index = (column + 1) * grid.sizeY();
                int floorTop = floor.getFirstAvailable(x, z) - 1;
                int surfaceTop = surface.getFirstAvailable(x, z) - 1;
                for (int y = grid.maxBlockY(); y >= bottom; ) {
                    int sectionBase = y & ~15;
                    int stop = Math.max(bottom, sectionBase);
                    var section = chunk.getSection(chunk.getSectionIndex(y));
                    for (; y >= stop; y--) {
                        BlockState fluidOrBarrier = fluids.amethyst$resolve(worldX, y, worldZ, densities.get(--index));
                        BlockState state = fluidOrBarrier == null ? solid : fluidOrBarrier;
                        if (state == air) continue;
                        section.setBlockState(x, y & 15, z, state, false);
                        // Below the top, Heightmap.update always returns immediately. Re-read only on change
                        // so existing heights that move down during retrogen remain correct.
                        if (y >= floorTop && floor.update(x, y, z, state)) floorTop = floor.getFirstAvailable(x, z) - 1;
                        if (y >= surfaceTop && surface.update(x, y, z, state)) surfaceTop = surface.getFirstAvailable(x, z) - 1;
                        if (aquifer.shouldScheduleFluidUpdate() && !state.getFluidState().isEmpty()) {
                            chunk.markPosForPostProcessing(cursor.set(worldX, y, worldZ));
                        }
                    }
                }
            }
        }
    }
}
