package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.voidclient.amethyst.AmethystDebugEntry;
import dev.voidclient.amethyst.DeferredSections;
import dev.voidclient.amethyst.DirectionalTerrain;
import dev.voidclient.amethyst.GpuTimings;
import dev.voidclient.amethyst.GpuTimings.Mark;
import dev.voidclient.amethyst.HorizonRenderer;
import dev.voidclient.amethyst.PlayerRenderState;
import dev.voidclient.amethyst.SectionDraws;
import dev.voidclient.amethyst.ShaderPacks;
import dev.voidclient.amethyst.TerrainBatches;
import java.util.EnumMap;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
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

/** The hooks of the shared class of this name, for a game whose steps each open their own render pass. */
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

    /** The game gets an empty list; {@link ChunkSectionsToRenderMixin} draws the batches in its place. */
    @Inject(method = "prepareChunkRenders", at = @At("HEAD"), cancellable = true)
    private void amethyst$prepareTerrain(Matrix4fc transform, CallbackInfoReturnable<ChunkSectionsToRender> callback) {
        var renderer = (LevelRenderer) (Object) this;
        SectionDraws.frame = null;
        SectionDraws.afterSolid = null;
        if (TerrainBatches.isVulkan() && renderer.sectionRenderDispatcher() != null) {
            var view = DirectionalTerrain.ENABLED ? DirectionalTerrain.View.of(levelRenderState.cameraRenderState.pos) : null;
            SectionDraws.frame = amethyst$batches.prepare(renderer.sectionRenderDispatcher(), renderer.visibleSections(),
                viewArea, textureManager, transform, true,
                // Distant terrain already showed these chunks: fading them in from the fog would flash a haze.
                HorizonRenderer.running() ? 0L : (long) (optionsRenderState.chunkSectionFadeInTime * 1000.0), view);
            SectionDraws.afterSolid = this::amethyst$drawHorizon;
            callback.setReturnValue(new ChunkSectionsToRender(textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView(),
                new EnumMap<>(ChunkSectionLayer.class), 0, new GpuBufferSlice[0]));
        }
    }

    /** After the near terrain, which hides much of it: hidden pixels then cost nothing. */
    @Unique
    private void amethyst$drawHorizon() {
        GpuTimings.mark(Mark.TERRAIN_END);
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Amethyst distant terrain",
                target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
            amethyst$horizon.draw(pass);
        }
        GpuTimings.mark(Mark.DISTANT_END);
    }

    @Inject(method = "render", at = @At("HEAD"))
    private void amethyst$prepareHorizon(GraphicsResourceAllocator allocator, DeltaTracker delta, boolean renderBlockOutline,
            CameraRenderState camera, Matrix4fc modelView, GpuBufferSlice fog, Vector4f fogColor, boolean sky,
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

    /** The shader pack draws before the game builds and uploads sections; see the shared class. */
    @Inject(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;compileSections(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private void amethyst$drawPackBeforeUploads(GraphicsResourceAllocator allocator, DeltaTracker delta,
            boolean renderBlockOutline, CameraRenderState camera, Matrix4fc modelView, GpuBufferSlice fog, Vector4f fogColor,
            boolean sky, CallbackInfo callback) {
        ShaderPacks.apply(camera, HorizonRenderer.levelProjection(),
            PlayerRenderState.extract(entityRenderDispatcher, delta.getGameTimeDeltaPartialTick(false)), entityRenderDispatcher);
    }

    /** With a pack running, building and uploading wait until the pack has finished the frame; see the shared class. */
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
    private void amethyst$endLevel(CallbackInfo callback) {
        GpuTimings.mark(Mark.LEVEL_END);
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void amethyst$shutdown(CallbackInfo callback) {
        amethyst$horizon.closeAll();
        amethyst$batches.close();
        GpuTimings.close();
        ShaderPacks.close();
    }

    @Inject(method = "resetLevelRenderData", at = @At("HEAD"))
    private void amethyst$releaseBuffers(CallbackInfo callback) {
        SectionDraws.frame = null;
        amethyst$horizon.close();
        amethyst$batches.close();
        GpuTimings.close();
        // Shader packs do not depend on the world: closing them here threw away the pack loaded in the menu.
        ShaderPacks.levelReset();
    }
}
