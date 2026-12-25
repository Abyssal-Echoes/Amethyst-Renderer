package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voidclient.amethyst.mixin.TextureManagerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;

/** The game's textures, whose classes differ between game versions. */
public final class GameTextures {
    private GameTextures() {}

    static AbstractTexture get(Identifier id) {
        return Minecraft.getInstance().getTextureManager().getTexture(id);
    }

    public static GpuTextureView view(AbstractTexture texture) {
        return texture.getTextureView();
    }

    public static GpuSampler sampler(AbstractTexture texture) {
        return texture.getSampler();
    }

    /** The picture of the block atlas, which the game makes anew when it reloads resources. */
    static GpuTextureView blocks() {
        var texture = get(TextureAtlas.LOCATION_BLOCKS);
        return texture == null ? null : view(texture);
    }

    static TextureAtlas blockAtlas() {
        return get(TextureAtlas.LOCATION_BLOCKS) instanceof TextureAtlas atlas ? atlas : null;
    }

    /** The path of a loaded texture, such as {@code textures/entity/cat/tabby.png}, or null. */
    static String path(GpuTextureView view) {
        try {
            var textures = ((TextureManagerAccessor) Minecraft.getInstance().getTextureManager()).amethyst$byPath();
            for (var entry : textures.entrySet()) {
                if (entry.getValue().getTextureView() == view) {
                    return entry.getKey().getPath();
                }
            }
        } catch (RuntimeException ignored) {
            // A texture that is not loaded yet: unknown.
        }
        return null;
    }

    /** Makes an image a texture that can be drawn by its name; the texture owns the image. */
    static void register(Identifier id, String label, NativeImage image) {
        Minecraft.getInstance().getTextureManager().register(id, new DynamicTexture(() -> label, image));
    }

    static void write(GpuTexture texture, NativeImage image) {
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(texture, image);
    }

    static void write(CommandEncoder encoder, GpuTexture texture, NativeImage image, int mip, int x, int y) {
        encoder.writeToTexture(texture, image, mip, 0, x, y);
    }
}
