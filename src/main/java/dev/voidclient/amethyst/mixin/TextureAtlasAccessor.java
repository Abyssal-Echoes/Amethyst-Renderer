package dev.voidclient.amethyst.mixin;

import java.util.Map;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The sprites of an atlas and its size, which shader packs need to tell blocks apart. */
@Mixin(TextureAtlas.class)
public interface TextureAtlasAccessor {
    @Accessor("texturesByName")
    Map<Identifier, TextureAtlasSprite> amethyst$sprites();

    @Accessor("width")
    int amethyst$width();

    @Accessor("height")
    int amethyst$height();
}
