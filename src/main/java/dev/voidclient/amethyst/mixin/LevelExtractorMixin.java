package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Entities the camera cannot see still cast shadows: with a shader pack that draws entity shadows, every entity
 * within the shadow map's reach is drawn. Ones off screen cost only their vertices, which the GPU then clips.
 */
@Mixin(LevelExtractor.class)
abstract class LevelExtractorMixin {
    @ModifyReturnValue(method = "isEntityVisible", at = @At("RETURN"))
    private boolean amethyst$castsShadow(boolean visible, Entity entity, Frustum frustum, double cameraX,
            double cameraY, double cameraZ, float partialTick, long frame) {
        if (visible || entity.isRemoved() || entity.isInvisible()) {
            return visible;
        }
        // Some entities are never drawn, wherever the camera looks: the rocket that pushes an elytra would sit in
        // the player's picture. Ones too far away for their size stay out as well.
        if (!entity.shouldRender(cameraX, cameraY, cameraZ)) {
            return false;
        }
        double reach = ShaderPacks.entityShadowReach();
        if (reach <= 0.0) {
            return false;
        }
        double dx = entity.getX() - cameraX;
        double dz = entity.getZ() - cameraZ;
        return dx * dx + dz * dz <= reach * reach && entity.level().hasChunkAt(entity.blockPosition());
    }

    /**
     * A section is first built only once its chunk and the eight around it have their light. The game takes a
     * chunk's light from a queue it works through a few chunks a frame, but lets the section be built as soon as the
     * chunk arrives. Built in between, the section had no sky light and drew nearly black until it was rebuilt, which
     * showed as dark flashes where normal terrain took over from distant terrain while flying. Distant terrain stays
     * in place of a chunk until its sections are built, so waiting leaves no gap. Later rebuilds are not delayed.
     */
    @WrapOperation(method = "extract", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/SectionUpdateTracker;hasAllNeighbors(Lnet/minecraft/client/multiplayer/ClientLevel;J)Z"))
    private boolean amethyst$waitForLight(SectionUpdateTracker tracker, ClientLevel level, long section,
            Operation<Boolean> original) {
        if (!original.call(tracker, level, section)) {
            return false;
        }
        var light = level.getLightEngine();
        int x = SectionPos.x(section);
        int z = SectionPos.z(section);
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (!light.lightOnInColumn(SectionPos.getZeroNode(x + dx, z + dz))) {
                    return false;
                }
            }
        }
        return true;
    }
}
