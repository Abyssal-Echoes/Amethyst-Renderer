package dev.voidclient.amethyst.mixin;

import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import dev.voidclient.amethyst.TerrainBatches;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(UberGpuBuffer.class)
abstract class UberGpuBufferMixin {
    @Shadow @Final private Object2ObjectOpenHashMap<?, ?> stagedAllocations;

    @Inject(method = "uploadStagedAllocations", at = @At("HEAD"))
    private void amethyst$invalidateCachedGpuCommands(GpuDevice device, StagingBuffer.Uploader uploader,
            CallbackInfoReturnable<Boolean> callback) {
        for (var mesh : stagedAllocations.keySet()) {
            TerrainBatches.beforeUpload(mesh);
        }
    }
}
