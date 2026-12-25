package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import dev.voidclient.amethyst.AmethystDebugEntry;
import dev.voidclient.amethyst.DeferredSections;
import dev.voidclient.amethyst.DirectionalTerrain;
import dev.voidclient.amethyst.GpuTimings;
import dev.voidclient.amethyst.GpuTimings.Mark;
import dev.voidclient.amethyst.HorizonRenderer;
import dev.voidclient.amethyst.ShaderPacks;
import dev.voidclient.amethyst.TerrainBatches;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
    @Shadow @Final private TextureManager textureManager;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private EntityRenderDispatcher entityRenderDispatcher;
    @Shadow @Final private OptionsRenderState optionsRenderState;
    @Shadow private ViewArea viewArea;
    @Unique private final TerrainBatches amethyst$batches = new TerrainBatches();
    @Unique private final HorizonRenderer amethyst$horizon = new HorizonRenderer();
    @Shadow private void compileSections(CameraRenderState camera) {}

    @Inject(method = "prepareChunkRendersIndirect", at = @At("HEAD"), cancellable = true)
    private void amethyst$prepareTerrain(Matrix4fc transform, boolean preserveOrder,
            CallbackInfoReturnable<ChunkSectionsToRender> callback) {
        var renderer = (LevelRenderer) (Object) this;
        if (TerrainBatches.isVulkan() && renderer.sectionRenderDispatcher() != null) {
            var view = DirectionalTerrain.ENABLED && !levelRenderState.renderWireframeTerrain
                ? DirectionalTerrain.View.of(levelRenderState.cameraRenderState.pos) : null;
            callback.setReturnValue(amethyst$batches.prepare(renderer.sectionRenderDispatcher(),
                renderer.visibleSections(), viewArea, textureManager, transform, preserveOrder,
                // Distant terrain already showed these chunks: fading them in from the fog would flash a haze.
                HorizonRenderer.running() ? 0L : Util.toMillis(optionsRenderState.chunkSectionFadeInTime), view));
        }
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void amethyst$prepareHorizon(GraphicsResourceAllocator allocator, boolean renderBlockOutline,
            CameraRenderState camera, GpuBufferSlice fog, Vector4f fogColor, boolean sky, boolean depth,
            CallbackInfo callback) {
        var minecraft = Minecraft.getInstance();
        GpuTimings.beginFrame(minecraft.debugEntries.isOverlayVisible()
            && minecraft.debugEntries.isCurrentlyEnabled(AmethystDebugEntry.ID));
        GpuTimings.mark(Mark.LEVEL_START);
        // Normally done once the last frame's pack finished; this covers frames drawn some other way.
        DeferredSections.run();
        ShaderPacks.beforeLevel();
        HorizonRenderer.sections = viewArea;
        HorizonRenderer.dispatcher = ((LevelRenderer) (Object) this).sectionRenderDispatcher();
        amethyst$horizon.prepare(camera);
    }

    /**
     * The shader pack draws the world once the game's own frame is done, and before the game builds and uploads
     * sections. It draws the terrain again from this frame's draw list, made before the uploads. An upload frees the
     * space of each mesh it replaces and of each translucent order it re-sorts, and may fill it with another
     * section's data at once. Drawn after that, a changed section showed someone else's blocks for one frame: trees
     * over water, holes into the water, dark triangles, flashes while moving.
     */
    @Inject(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;compileSections(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void amethyst$drawPackBeforeUploads(GraphicsResourceAllocator allocator, boolean renderBlockOutline,
            CameraRenderState camera, GpuBufferSlice fog, Vector4f fogColor, boolean sky, boolean depth,
            CallbackInfo callback) {
        ShaderPacks.apply(camera, HorizonRenderer.levelProjection(),
            levelRenderState.playerRenderState, entityRenderDispatcher);
    }

    /**
     * A shader pack draws its water, and distant water's depth, after the hand, once this method has returned. The
     * game builds and uploads sections at the end of this method, and an upload frees and refills the space of the
     * meshes it replaces, so water drawn after it from this frame's list showed holes into the sea floor and black
     * blocks while moving. With a pack running, building and uploading wait until the pack has finished the frame;
     * {@link dev.voidclient.amethyst.DeferredSections#run} does them then.
     */
    @WrapOperation(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;compileSections(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void amethyst$deferCompile(LevelRenderer renderer, CameraRenderState camera, Operation<Void> original) {
        if (!ShaderPacks.finishesLater()) {
            original.call(renderer, camera);
            return;
        }
        DeferredSections.defer(() -> {
            compileSections(camera);
            var dispatcher = renderer.sectionRenderDispatcher();
            if (dispatcher != null) {
                dispatcher.lock();
                try {
                    dispatcher.uploadTerrainBuffersToGpu();
                } finally {
                    dispatcher.unlock();
                }
            }
        });
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;uploadTerrainBuffersToGpu()V"))
    private void amethyst$deferUpload(SectionRenderDispatcher dispatcher, Operation<Void> original) {
        if (!DeferredSections.pending()) {
            original.call(dispatcher);
        }
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void amethyst$endLevel(GraphicsResourceAllocator allocator, boolean renderBlockOutline,
            CameraRenderState camera, GpuBufferSlice fog, Vector4f fogColor, boolean sky, boolean depth,
            CallbackInfo callback) {
        GpuTimings.mark(Mark.LEVEL_END);
    }

    @Inject(method = "executeSolid", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;renderGroup(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayerGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/textures/GpuSampler;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Z)V",
        shift = At.Shift.AFTER))
    private void amethyst$drawHorizon(ChunkSectionsToRender chunks, FeatureRenderDispatcher.PreparedFrame features,
            RenderPass pass, CallbackInfo callback) {
        // After the near terrain, which hides much of it: hidden pixels then cost nothing.
        GpuTimings.mark(Mark.TERRAIN_END);
        amethyst$horizon.draw(pass);
        GpuTimings.mark(Mark.DISTANT_END);
    }

    @Inject(method = "executeSolid", at = @At("TAIL"))
    private void amethyst$solidDone(ChunkSectionsToRender chunks, FeatureRenderDispatcher.PreparedFrame features,
            RenderPass pass, CallbackInfo callback) {
        GpuTimings.mark(Mark.SOLID_END);
    }

    @Inject(method = {"executeClassicTransparency", "executeOit"}, at = @At("HEAD"), require = 1)
    private void amethyst$translucentStart(CallbackInfo callback) {
        GpuTimings.mark(Mark.TRANSLUCENT_START);
    }

    @Inject(method = {"executeClassicTransparency", "executeOit"}, at = @At("TAIL"), require = 1)
    private void amethyst$translucentEnd(CallbackInfo callback) {
        GpuTimings.mark(Mark.TRANSLUCENT_END);
    }

    @Inject(method = "executeSolid", at = @At("HEAD"))
    private void amethyst$terrainStart(ChunkSectionsToRender chunks, FeatureRenderDispatcher.PreparedFrame features,
            RenderPass pass, CallbackInfo callback) {
        GpuTimings.mark(Mark.TERRAIN_START);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void amethyst$shutdown(CallbackInfo callback) {
        amethyst$horizon.closeAll();
        amethyst$releaseRenderingResources();
    }

    @Inject(method = "resetLevelRenderData", at = @At("HEAD"))
    private void amethyst$releaseBuffers(CallbackInfo callback) {
        amethyst$horizon.close();
        amethyst$batches.close();
        GpuTimings.close();
        // Shader packs do not depend on the world: closing them here threw away the pack loaded in the menu.
        ShaderPacks.levelReset();
    }

    @Unique
    private void amethyst$releaseRenderingResources() {
        amethyst$batches.close();
        GpuTimings.close();
        ShaderPacks.close();
    }
}
