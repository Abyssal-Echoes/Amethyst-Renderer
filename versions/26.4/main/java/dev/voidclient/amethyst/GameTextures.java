package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voidclient.amethyst.mixin.TextureEntryAccessor;
import dev.voidclient.amethyst.mixin.TextureManagerAccessor;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;

/** The game's textures, whose classes differ between game versions. */
public final class GameTextures {
    private static final int MAX_UNUSED = 8;
    private static final Map<Unused, GpuTextureView> UNUSED = new LinkedHashMap<>(16, 0.75F, true);

    private record Unused(GpuFormat format, int width, int height) {}

    private GameTextures() {}

    static TextureHandle get(Identifier id) {
        return Minecraft.getInstance().getTextureManager().getTexture(id);
    }

    public static GpuTextureView view(TextureHandle texture) {
        return texture.textureView();
    }

    public static GpuSampler sampler(TextureHandle texture) {
        return texture.sampler();
    }

    public static GpuTextureView view(TextureAtlas atlas) {
        return atlas.getTexture().textureView();
    }

    public static GpuSampler sampler(TextureAtlas atlas) {
        return atlas.getTexture().sampler();
    }

    /** The picture of the block atlas, which the game makes anew when it reloads resources. */
    static GpuTextureView blocks() {
        var texture = get(TextureAtlas.LOCATION_BLOCKS);
        return texture == null ? null : view(texture);
    }

    static TextureAtlas blockAtlas() {
        return Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
    }

    /** The path of a loaded texture, such as {@code textures/entity/cat/tabby.png}, or null. */
    static String path(GpuTextureView view) {
        try {
            var textures = ((TextureManagerAccessor) Minecraft.getInstance().getTextureManager()).amethyst$byPath();
            for (var entry : textures.entrySet()) {
                var texture = ((TextureEntryAccessor) entry.getValue()).amethyst$current();
                if (texture != null && texture.textureView() == view) {
                    return entry.getKey().getPath();
                }
            }
        } catch (RuntimeException ignored) {
            // A texture that is not loaded yet: unknown.
        }
        return null;
    }

    /** Makes an image a texture that can be drawn by its name, and closes the image. */
    static void register(Identifier id, String label, NativeImage image) {
        try (image) {
            Minecraft.getInstance().getTextureManager().registerProvider(id,
                new ExternalTextureProvider(TextureResources.from2dImage(() -> label, image)));
        }
    }

    static void write(GpuTexture texture, NativeImage image) {
        write(RenderSystem.getDevice().createCommandEncoder(), texture, image, 0, 0, 0);
    }

    static void write(CommandEncoder encoder, GpuTexture texture, NativeImage image, int mip, int x, int y) {
        image.writeToGpuTexture(encoder, texture, mip, 0, x, y);
    }

    /** A picture nobody reads, for an output that has nowhere to go: pipelines need all their attachments here. */
    static GpuTextureView unused(GpuFormat format, int width, int height) {
        var key = new Unused(format, width, height);
        var view = UNUSED.get(key);
        if (view == null) {
            if (UNUSED.size() >= MAX_UNUSED) {
                var oldest = UNUSED.entrySet().iterator().next();
                UNUSED.remove(oldest.getKey());
                oldest.getValue().close();
                oldest.getValue().texture().close();
            }
            var device = RenderSystem.getDevice();
            view = device.createTextureView(device.createTexture(() -> "Amethyst unused output",
                GpuTexture.USAGE_RENDER_ATTACHMENT, format, width, height, 1, 1));
            UNUSED.put(key, view);
        }
        return view;
    }
}
