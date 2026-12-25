package dev.voidclient.amethyst;

import dev.voidclient.amethyst.mixin.TooltipAccessor;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;

/** The parts of the game's menus that differ between game versions. */
final class GameGui {
    private GameGui() {}

    static void image(GuiGraphicsExtractor graphics, Identifier id, int x, int y, int size) {
        graphics.blit(RenderPipelines.GUI_TEXTURED, id, x, y, 0.0F, 0.0F, size, size, size, size);
    }

    static SimpleSoundInstance click(float pitch, float volume) {
        return SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK.value(), pitch, volume);
    }

    /** Sets an option as its own button would. */
    static <T> void choose(OptionInstance.CycleableValueSet<T> values, OptionInstance<T> option, T value) {
        values.valueSetter().set(option, value);
    }

    static Component text(Tooltip tooltip) {
        return ((TooltipAccessor) (Object) tooltip).amethyst$message();
    }
}
