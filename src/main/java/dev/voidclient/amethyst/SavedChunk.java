package dev.voidclient.amethyst;

import dev.voidclient.amethyst.servermixin.ChunkMapAccessor;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;

/** Reads a saved chunk's blocks without loading it into the world. */
final class SavedChunk {
    private SavedChunk() {}

    /** Returns null for a chunk that never finished generating: it has no final surface. */
    static ProtoChunk decode(ServerLevel level, ChunkPos position, CompoundTag tag) {
        if (NbtUtils.getDataVersion(tag, -1) < SharedConstants.getCurrentVersion().dataVersion().version()) {
            tag = ((ChunkMapAccessor) level.getChunkSource().chunkMap).amethyst$upgradeChunkTag(tag);
        }
        var data = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
        var surface = data.heightmaps().get(Heightmap.Types.WORLD_SURFACE);
        if (surface == null) {
            return null;
        }
        var chunk = new ProtoChunk(position, UpgradeData.EMPTY, level, level.palettedContainerFactory(), null);
        // Biome lookups check the status, and a new chunk would report that it has none yet.
        chunk.setPersistedStatus(data.chunkStatus());
        var sections = chunk.getSections();
        for (var section : data.sectionData()) {
            int index = section.y() - level.getMinSectionY();
            if (index >= 0 && index < sections.length && section.chunkSection() != null) {
                sections[index] = section.chunkSection();
            }
        }
        chunk.setHeightmap(Heightmap.Types.WORLD_SURFACE, surface);
        return chunk;
    }
}
