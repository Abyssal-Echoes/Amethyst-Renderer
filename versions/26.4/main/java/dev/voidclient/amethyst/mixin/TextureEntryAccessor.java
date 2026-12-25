package dev.voidclient.amethyst.mixin;

import net.minecraft.client.renderer.texture.TextureHandle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.client.renderer.texture.TextureManager$Entry")
public interface TextureEntryAccessor {
    @Accessor("current")
    TextureHandle amethyst$current();
}
