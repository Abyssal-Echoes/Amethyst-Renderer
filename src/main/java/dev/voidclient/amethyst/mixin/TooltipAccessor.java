package dev.voidclient.amethyst.mixin;

import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A tooltip's text, shown as the description of a vanilla option. */
@Mixin(Tooltip.class)
public interface TooltipAccessor {
    @Accessor("message")
    Component amethyst$message();
}
