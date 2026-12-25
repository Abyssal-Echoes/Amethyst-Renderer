package dev.voidclient.amethyst.mixin;

import java.util.Map;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The values are the game's own entries; see {@link TextureEntryAccessor}. */
@Mixin(TextureManager.class)
public interface TextureManagerAccessor {
    @Accessor("byPath")
    Map<Identifier, Object> amethyst$byPath();
}
