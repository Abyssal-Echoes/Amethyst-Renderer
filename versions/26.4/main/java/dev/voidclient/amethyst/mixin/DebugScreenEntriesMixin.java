package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.AmethystDebugEntry;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.core.Registry;
import net.minecraft.core.WritableRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds Amethyst's entry to the list that F3+F6 offers. */
@Mixin(DebugScreenEntries.class)
abstract class DebugScreenEntriesMixin {
    @Inject(method = "bootstrap", at = @At("TAIL"))
    private static void amethyst$register(WritableRegistry<DebugScreenEntry> registry, CallbackInfo info) {
        Registry.register(registry, AmethystDebugEntry.ID, new AmethystDebugEntry());
    }
}
