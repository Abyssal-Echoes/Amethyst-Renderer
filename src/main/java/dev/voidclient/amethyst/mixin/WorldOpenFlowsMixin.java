package dev.voidclient.amethyst.mixin;

import dev.voidclient.amethyst.JoinWarning;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.core.HolderLookup;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldOpenFlows.class)
abstract class WorldOpenFlowsMixin {
    @Inject(method = "openWorld", at = @At("HEAD"), cancellable = true)
    private void amethyst$beforeOpen(String id, Runnable cancel, CallbackInfo callback) {
        var flows = (WorldOpenFlows) (Object) this;
        if (JoinWarning.intercept(Minecraft.getInstance(), () -> flows.openWorld(id, cancel), cancel)) {
            callback.cancel();
        }
    }

    @Inject(method = "createFreshLevel", at = @At("HEAD"), cancellable = true)
    private void amethyst$beforeCreate(String id, LevelSettings settings, WorldOptions options,
            Function<HolderLookup.Provider, WorldDimensions> dimensions, Screen parent, CallbackInfo callback) {
        var flows = (WorldOpenFlows) (Object) this;
        var minecraft = Minecraft.getInstance();
        var previous = minecraft.gui.screen();
        if (JoinWarning.intercept(minecraft, () -> flows.createFreshLevel(id, settings, options, dimensions, parent),
                () -> minecraft.gui.setScreen(previous))) {
            callback.cancel();
        }
    }
}
