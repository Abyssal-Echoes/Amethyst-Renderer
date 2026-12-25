package dev.voidclient.amethyst.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/** Scratch space for a single buildSurface invocation. Never shared with another chunk or retained by a worker. */
public final class SurfaceColumn {
    private final LevelChunkSection[] sections;
    private final BlockState[] states;
    private final int minY;
    private final Heightmap surface;
    private final Heightmap floor;
    private int x, z, bottom, top, belowBoth;

    public static boolean supported(ChunkAccess chunk) {
        return chunk.getClass() == ProtoChunk.class && chunk.getPersistedStatus() == ChunkStatus.BIOMES
            && chunk.hasPrimedHeightmap(Heightmap.Types.OCEAN_FLOOR_WG)
            && chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE_WG);
    }

    public SurfaceColumn(ChunkAccess chunk) {
        sections = chunk.getSections();
        minY = chunk.getMinY();
        states = new BlockState[chunk.getHeight()];
        surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        floor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
    }

    public void begin(BlockPos column) {
        x = column.getX() & 15;
        z = column.getZ() & 15;
        bottom = states.length;
        top = -1;
        refreshHeights();
    }

    public void refreshHeights() {
        belowBoth = Math.min(surface.getFirstAvailable(x, z), floor.getFirstAvailable(x, z)) - 1;
    }

    // The stone depth probe descends ahead of the main cursor. Only that cursor writes, at its current Y,
    // so the still-unconsumed interval is immutable. No extension passes use this cache.
    public BlockState read(int y) {
        int i = y - minY;
        if (i < 0 || i >= states.length) return Blocks.VOID_AIR.defaultBlockState();
        if (i >= bottom && i <= top) return states[i];
        if (i != bottom - 1 || top < 0) top = i;
        bottom = i;
        LevelChunkSection section = sections[i >>> 4];
        return states[i] = section.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : section.getBlockState(x, y & 15, z);
    }

    // At BIOMES only the two worldgen heightmaps exist. Both updates would immediately return below their tops.
    // Leave all surface, fluid (postprocessing) and out-of-range writes to the original block column.
    public boolean replaceBuried(int y, BlockState state) {
        int i = y - minY;
        if (y >= belowBoth || i < 0 || i >= states.length || !state.getFluidState().isEmpty()) return false;
        if (states[i] != state) sections[i >>> 4].setBlockState(x, y & 15, z, state);
        states[i] = state;
        return true;
    }
}
