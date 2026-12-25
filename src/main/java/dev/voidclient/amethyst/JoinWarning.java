package dev.voidclient.amethyst;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;

public final class JoinWarning extends ConfirmScreen {
    private Checkbox dismiss;

    private JoinWarning(Minecraft minecraft, Runnable proceed, Runnable cancel) {
        super(accepted -> {
            if (!accepted) {
                cancel.run();
                return;
            }
            if (minecraft.gui.screen() instanceof JoinWarning warning && warning.dismiss.selected()) {
                GraphicsProfiles.dismissOpenGlWarning();
            }
            GraphicsProfiles.continueJoin(proceed);
        }, Component.literal("Amethyst Renderer requires Vulkan"),
            Component.literal("OpenGL is active. Continue with Minecraft’s default renderer, or go back to change your graphics settings."),
            Component.literal("Continue"), Component.literal("Go back"));
    }

    public static boolean intercept(Minecraft minecraft, Runnable proceed, Runnable cancel) {
        if (TerrainBatches.isVulkan() || GraphicsProfiles.skipJoinWarning()) {
            return false;
        }
        minecraft.gui.setScreen(new JoinWarning(minecraft, proceed, cancel));
        return true;
    }

    @Override
    protected void addAdditionalText() {
        dismiss = layout.addChild(Checkbox.builder(Component.literal("Don’t show again"), font).build());
    }
}
