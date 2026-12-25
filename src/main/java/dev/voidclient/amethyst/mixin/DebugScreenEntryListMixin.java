package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.AmethystDebugEntry;
import java.util.Map;
import net.minecraft.client.gui.components.debug.DebugScreenEntryList;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.gui.components.debug.DebugScreenProfile;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Shows Amethyst's entry in the built-in F3 profiles, and in custom ones that do not name it. */
@Mixin(DebugScreenEntryList.class)
abstract class DebugScreenEntryListMixin {
    @Shadow
    @Final
    private Map<Identifier, DebugScreenEntryStatus> allStatuses;

    @Shadow
    public abstract void rebuildCurrentList();

    /**
     * A custom profile saved before Amethyst was installed, or by Sodium or Iris, does not name its entry, which
     * would leave it hidden: it starts shown. Switching it off with F3+F6 is saved and kept.
     */
    @Inject(method = "load", at = @At("TAIL"))
    private void amethyst$showWhenUnnamed(CallbackInfo info) {
        if (allStatuses.putIfAbsent(AmethystDebugEntry.ID, DebugScreenEntryStatus.IN_OVERLAY) == null) {
            rebuildCurrentList();
        }
    }

    @Inject(method = "resetToProfile", at = @At("TAIL"))
    private void amethyst$showInProfile(DebugScreenProfile profile, CallbackInfo info) {
        allStatuses.put(AmethystDebugEntry.ID, DebugScreenEntryStatus.IN_OVERLAY);
    }
}
