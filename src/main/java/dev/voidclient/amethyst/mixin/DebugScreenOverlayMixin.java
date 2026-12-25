package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.AmethystDebugEntry;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Puts Amethyst's F3 lines together in the left column, after the game's first blocks of numbers. */
@Mixin(DebugScreenOverlay.class)
abstract class DebugScreenOverlayMixin {
    @ModifyArg(method = "extractRenderState", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/gui/components/DebugScreenOverlay;extractLines(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Ljava/util/List;ZI)V",
        ordinal = 0), index = 1)
    private List<String> amethyst$addLines(List<String> left) {
        var ours = AmethystDebugEntry.take();
        if (ours.isEmpty()) {
            return left;
        }
        var lines = new ArrayList<>(left);
        // After the frame rate line and the block of chunk and entity counts under it, each ended by a blank line.
        int blanks = 0;
        int at = lines.size();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).isEmpty() && ++blanks == 2) {
                at = i + 1;
                break;
            }
        }
        if (at == lines.size() && !lines.isEmpty() && !lines.getLast().isEmpty()) {
            lines.add("");
            at = lines.size();
        }
        ours.add("");
        lines.addAll(at, ours);
        return lines;
    }
}
