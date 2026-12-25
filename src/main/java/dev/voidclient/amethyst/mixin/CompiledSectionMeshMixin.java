package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.DirectionalTerrain;
import dev.voidclient.amethyst.GamePipelines;
import dev.voidclient.amethyst.TerrainBatches;
import dev.voidclient.amethyst.TerrainMesh;
import dev.voidclient.amethyst.TerrainVertices;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.TranslucencyPointOfView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CompiledSectionMesh.class)
abstract class CompiledSectionMeshMixin implements TerrainMesh {
    @Unique private int[] amethyst$solidRanges;
    @Unique private int[] amethyst$cutoutRanges;
    @Unique private Slot amethyst$solidSlot;
    @Unique private Slot amethyst$cutoutSlot;
    @Unique private Slot amethyst$translucentSlot;
    @Unique private boolean amethyst$tracked;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void amethyst$groupFaces(TranslucencyPointOfView pointOfView, SectionCompiler.Results results,
            long started, CallbackInfo callback) {
        if (!TerrainBatches.isVulkan()) {
            return;
        }
        // Always marks face directions, which shader packs read as normals; sorts only with culling on.
        var solid = results.renderedLayers.get(ChunkSectionLayer.SOLID);
        if (solid != null) {
            amethyst$solidRanges = TerrainVertices.group(solid,
                DirectionalTerrain.ENABLED && GamePipelines.terrain().isCull());
        }
        var cutout = results.renderedLayers.get(ChunkSectionLayer.CUTOUT);
        if (cutout != null) {
            amethyst$cutoutRanges = TerrainVertices.group(cutout,
                DirectionalTerrain.ENABLED && GamePipelines.terrain().isCull());
        }
        // Water and other translucent terrain get their directions too. Unmarked, every water face read as facing
        // up, so a waterfall's sides reflected the sky in bright streaks.
        var translucent = results.renderedLayers.get(ChunkSectionLayer.TRANSLUCENT);
        if (translucent != null) {
            TerrainVertices.group(translucent, false, false);
        }
    }

    @Override
    public int[] amethyst$ranges(ChunkSectionLayer layer) {
        return switch (layer) {
            case SOLID -> amethyst$solidRanges;
            case CUTOUT -> amethyst$cutoutRanges;
            default -> null;
        };
    }

    @Override
    public Slot amethyst$slot(ChunkSectionLayer layer) {
        return switch (layer) {
            case SOLID -> amethyst$solidSlot;
            case CUTOUT -> amethyst$cutoutSlot;
            case TRANSLUCENT -> amethyst$translucentSlot;
        };
    }

    @Override
    public void amethyst$setSlot(ChunkSectionLayer layer, Slot slot) {
        switch (layer) {
            case SOLID -> amethyst$solidSlot = slot;
            case CUTOUT -> amethyst$cutoutSlot = slot;
            case TRANSLUCENT -> amethyst$translucentSlot = slot;
        }
    }

    @Override
    public void amethyst$track() {
        amethyst$tracked = true;
    }

    @Override
    public boolean amethyst$invalidate() {
        amethyst$solidSlot = null;
        amethyst$cutoutSlot = null;
        amethyst$translucentSlot = null;
        boolean tracked = amethyst$tracked;
        amethyst$tracked = false;
        return tracked;
    }
}
