package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import org.slf4j.LoggerFactory;

/** Register the supplied artwork directly so a bare Fabric Loader install can display it. */
final class CrystalIcon {
    private static final Identifier ID = Identifier.fromNamespaceAndPath("amethyst_renderer", "menu_crystal");
    private static boolean tried, ready;

    static void draw(GuiGraphicsExtractor graphics, int x, int y, int size) {
        if (!tried) {
            tried = true;
            try (var stream = CrystalIcon.class.getResourceAsStream("/amethyst/menu-crystal.png")) {
                if (stream == null) throw new IOException("Missing menu crystal");
                try (var source = NativeImage.read(stream)) {
                    var icon = new NativeImage(192, 192, false);
                    source.resizeSubRectTo(0, 0, source.getWidth(), source.getHeight(), icon);
                    var texture = new DynamicTexture(() -> "Amethyst menu crystal", icon);
                    Minecraft.getInstance().getTextureManager().register(ID, texture);
                    ready = true;
                }
            } catch (IOException | RuntimeException error) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Cannot load menu crystal", error);
            }
        }
        if (ready) {
            graphics.blit(RenderPipelines.GUI_TEXTURED, ID, x, y, 0.0F, 0.0F, size, size, size, size);
        } else {
            AmethystSettingsScreen.drawLogo(graphics, x + (size - 15) / 2, y + (size - 15) / 2, 1);
        }
    }
}
