package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.entity.Pose;

/**
 * Draws the player for the shadow map alone, when the frame's own draws lack it: in first person, and with packs
 * that turn entity shadows off but keep the player's. The game's renderer submits it, so armor, elytra, held items
 * and what other mods put on the player cast shadows too.
 */
final class PlayerShadow {
    private SubmitNodeStorage submits;

    /** The player's draws, or an empty list; {@code alone} when the pack wants no other entity's shadow. */
    List<EntityDraws.Draw> build(CameraRenderState camera, PlayerRenderState player, EntityRenderDispatcher dispatcher,
            boolean alone) {
        EntityDraws.BODY.clear();
        var state = player.avatarRenderState;
        if (!player.hasPlayer || state == null || state.isInvisible || state.isSpectator) {
            return EntityDraws.BODY;
        }
        // The level already includes the body when the camera is detached or the player is sleeping.
        if (!alone && (!camera.isFirstPerson || state.hasPose(Pose.SLEEPING))) {
            return EntityDraws.BODY;
        }
        if (submits == null) {
            submits = new SubmitNodeStorage();
        }
        submit(state, camera, dispatcher);
        if (alone) {
            submitRide(camera, dispatcher);
        }
        // The game has already taken the camera's rotation off again, which every draw of the level is made with.
        var view = RenderSystem.getModelViewStack();
        view.pushMatrix();
        view.mul(camera.viewRotationMatrix);
        EntityDraws.begin(EntityDraws.BODY);
        try {
            GamePipelines.drawFeatures(submits);
        } finally {
            EntityDraws.stop();
            view.popMatrix();
        }
        return EntityDraws.BODY;
    }

    /** As in Iris, what the player rides, and who rides along, comes with the player. */
    private void submitRide(CameraRenderState camera, EntityRenderDispatcher dispatcher) {
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        if (player == null || !player.isPassenger()) {
            return;
        }
        float partial = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        player.getRootVehicle().getSelfAndPassengers().filter(entity -> entity != player && !entity.isInvisible())
            .forEach(entity -> submit(dispatcher.extractEntity(entity, partial), camera, dispatcher));
    }

    private void submit(EntityRenderState state, CameraRenderState camera, EntityRenderDispatcher dispatcher) {
        dispatcher.submit(state, camera, state.x - camera.pos.x, state.y - camera.pos.y, state.z - camera.pos.z,
            new PoseStack(), submits);
    }
}
