package dev.voidclient.amethyst.worldgen;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;

/** A chunk made only to be looked at from afar. Far below the ground it may be plain stone, which nobody can see. */
public final class ScratchChunk extends ProtoChunk {
    /** Generation leaves out what lies below this height. */
    private volatile int bottom;
    private final PalettedContainerFactory factory;

    ScratchChunk(ChunkPos pos, ServerLevel level) {
        super(pos, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
        factory = level.palettedContainerFactory();
        bottom = getMinY();
    }

    void plainBelow(int y, BlockState stone) {
        for (int i = 0; i < getSectionIndex(y); i++) {
            sections[i] = new LevelChunkSection(new PalettedContainer<>(stone, factory.blockStatesStrategy()),
                sections[i].getBiomes());
        }
        bottom = y;
    }

    /** The lowest height of a chunk that needs its own blocks, given its world's. */
    public static int bottom(ChunkAccess chunk, int minY) {
        return chunk instanceof ScratchChunk scratch ? Math.max(minY, scratch.bottom) : minY;
    }

    /** Whether a chunk works like the game's own while it is made. */
    static boolean plain(ChunkAccess chunk) {
        return chunk.getClass() == ProtoChunk.class || chunk instanceof ScratchChunk;
    }
}
