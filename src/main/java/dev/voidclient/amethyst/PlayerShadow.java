package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.voidclient.amethyst.mixin.AvatarRendererAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.Pose;

/** Reuse the game's extracted avatar and animated skin for the shadow pass only. */
final class PlayerShadow implements AutoCloseable {
    private ByteBufferBuilder scratch;
    private GpuBuffer vertices;

    EntityDraws.Draw build(CommandEncoder encoder, CameraRenderState camera, PlayerRenderState player,
            EntityRenderDispatcher dispatcher, int entityId) {
        var state = player.avatarRenderState;
        // The level already includes the body when the camera is detached or the player is sleeping.
        if (!camera.isFirstPerson || !player.hasPlayer || state == null || state.isInvisible || state.isSpectator
                || state.hasPose(Pose.SLEEPING)) return null;
        var renderer = dispatcher.getRenderer(state);
        var transforms = (AvatarRendererAccessor) renderer;
        var offset = renderer.getRenderOffset(state);
        var pose = new PoseStack();
        pose.translate(state.x - camera.pos.x + offset.x, state.y - camera.pos.y + offset.y,
            state.z - camera.pos.z + offset.z);
        pose.scale(state.scale, state.scale, state.scale);
        transforms.amethyst$rotate(state, pose, state.bodyRot, state.scale);
        pose.scale(-1, -1, 1);
        transforms.amethyst$scale(state, pose);
        pose.translate(0, -1.501F, 0);

        if (scratch == null) scratch = new ByteBufferBuilder(16384);
        var builder = new BufferBuilder(scratch, PrimitiveTopology.QUADS, DefaultVertexFormat.ENTITY);
        var model = renderer.getModel();
        model.setupAnim(state);
        model.renderToBuffer(pose, builder, state.lightCoords, OverlayTexture.NO_OVERLAY, -1);
        try (var mesh = builder.build()) {
            if (mesh == null) return null;
            var data = mesh.vertexBuffer();
            if (vertices == null || vertices.size() < data.remaining()) {
                if (vertices != null) vertices.close();
                vertices = RenderSystem.getDevice().createBuffer(() -> "Amethyst player shadow",
                    GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, Math.max(16384, data.remaining()));
            }
            encoder.writeToBuffer(vertices.slice(0, data.remaining()), data);
            int count = mesh.drawState().indexCount();
            var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            var texture = Minecraft.getInstance().getTextureManager().getTexture(renderer.getTextureLocation(state));
            return new EntityDraws.Draw(EntityDraws.Kind.OPAQUE,
                RenderSystem.getDynamicUniforms().writeTransform(camera.viewRotationMatrix),
                RenderSystem.getProjectionMatrixBuffer(), texture.getTextureView(), texture.getSampler(), vertices,
                indices.getBuffer(count), indices.type(), count, 0, 0, entityId, -1, -1, EntityDraws.STAGE_ENTITIES);
        }
    }

    @Override public void close() {
        if (vertices != null) vertices.close();
        if (scratch != null) scratch.close();
        vertices = null;
        scratch = null;
    }
}
