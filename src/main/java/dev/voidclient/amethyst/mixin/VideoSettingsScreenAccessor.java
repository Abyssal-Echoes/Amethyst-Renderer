package dev.voidclient.amethyst.mixin;

import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The game's own lists of video options, so Amethyst's screen offers exactly what the game's would. */
@Mixin(VideoSettingsScreen.class)
public interface VideoSettingsScreenAccessor {
    @Invoker("displayOptions")
    static OptionInstance<?>[] amethyst$displayOptions(Options options) {
        throw new AssertionError();
    }

    @Invoker("qualityOptions")
    static OptionInstance<?>[] amethyst$qualityOptions(Options options) {
        throw new AssertionError();
    }

    @Invoker("preferenceOptions")
    static OptionInstance<?>[] amethyst$preferenceOptions(Options options) {
        throw new AssertionError();
    }
}
