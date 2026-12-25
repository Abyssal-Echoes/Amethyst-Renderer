package dev.voidclient.amethyst.mixin;

import java.util.function.Function;
import net.minecraft.client.OptionInstance;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The name, value text and tooltip of a vanilla option, for Amethyst's own video settings. */
@Mixin(OptionInstance.class)
public interface OptionInstanceAccessor<T> {
    @Accessor("caption")
    Component amethyst$caption();

    @Accessor("toString")
    Function<T, Component> amethyst$valueText();

    @Accessor("tooltip")
    OptionInstance.TooltipSupplier<T> amethyst$tooltip();
}
