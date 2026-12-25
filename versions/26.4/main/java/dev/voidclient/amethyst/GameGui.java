package dev.voidclient.amethyst;

import dev.voidclient.amethyst.mixin.TooltipAccessor;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;

/** The parts of the game's menus that differ between game versions. */
final class GameGui {
    private GameGui() {}

    static void image(GuiGraphicsExtractor graphics, Identifier id, int x, int y, int size) {
        graphics.blit(GuiPipeline.TEXTURED, id, x, y, 0.0F, 0.0F, size, size, size, size);
    }

    static SimpleSoundInstance click(float pitch, float volume) {
        return SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, pitch, volume);
    }

    /** Sets an option as its own button would. */
    static <T> void choose(OptionInstance.CycleableValueSet<T> values, OptionInstance<T> option, T value) {
        option.set(value);
    }

    static Component text(Tooltip tooltip) {
        var text = Component.empty();
        for (var line : ((TooltipAccessor) (Object) tooltip).amethyst$messages()) {
            if (!text.getSiblings().isEmpty()) text.append("\n");
            text.append(line);
        }
        return text;
    }
}
