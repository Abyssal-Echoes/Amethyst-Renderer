package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.IndexType;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/** Draw data that Amethyst attaches to a compiled section mesh. Render thread only, except for the ranges. */
public interface TerrainMesh {
    /** Where one layer lives in the shared terrain buffers. Allocations only move when a mesh is uploaded again. */
    record Slot(GpuBuffer vertices, GpuBuffer indices, int firstIndex, int baseVertex, int indexCount,
            IndexType indexType, int[] ranges, int faceMask) {
        // A compiled mesh has immutable layers. Missing GPU allocations, in contrast, must be retried.
        static final Slot EMPTY = new Slot(null, null, 0, 0, 0, null, null, 0);
    }

    /** Quad offsets of each face group, or null when the layer was not grouped. */
    int[] amethyst$ranges(ChunkSectionLayer layer);

    Slot amethyst$slot(ChunkSectionLayer layer);

    void amethyst$setSlot(ChunkSectionLayer layer, Slot slot);

    /** Records that the current draw list looked at this mesh, even if it was not ready to draw. */
    void amethyst$track();

    /** Forgets the slots before an upload. Returns whether the current draw list may depend on this mesh. */
    boolean amethyst$invalidate();
}
