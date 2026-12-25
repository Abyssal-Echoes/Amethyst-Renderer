package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.AmethystSettingsScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VideoSettingsScreen.class)
abstract class VideoSettingsMixin extends OptionsSubScreen {
    private VideoSettingsMixin() {
        super(null, null, Component.empty());
    }

    @Inject(method = "addOptions", at = @At("TAIL"))
    private void amethyst$addSettingsButton(CallbackInfo callback) {
        var screen = (VideoSettingsScreen) (Object) this;
        list.addHeader(Component.literal("Amethyst Renderer").withStyle(ChatFormatting.BOLD, ChatFormatting.UNDERLINE, ChatFormatting.YELLOW));
        list.addBig(Button.builder(Component.literal("Amethyst Settings..."),
                button -> minecraft.gui.setScreen(new AmethystSettingsScreen(screen)))
            .tooltip(Tooltip.create(Component.literal(
                "Render distance limits, distant terrain, DLSS and performance options, per world or dimension.")))
            .build());
    }
}
