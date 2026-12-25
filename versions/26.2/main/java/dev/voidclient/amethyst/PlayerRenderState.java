package dev.voidclient.amethyst;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;

/** The player whose eyes the camera is at, as later game versions extract it with the level. */
public final class PlayerRenderState {
    public final AvatarRenderState avatarRenderState;
    public final boolean hasPlayer;

    private PlayerRenderState(AvatarRenderState state) {
        avatarRenderState = state;
        hasPlayer = state != null;
    }

    public static PlayerRenderState extract(EntityRenderDispatcher dispatcher, float partialTicks) {
        var player = Minecraft.getInstance().player;
        return new PlayerRenderState(player != null && dispatcher.extractEntity(player, partialTicks)
            instanceof AvatarRenderState state ? state : null);
    }
}
