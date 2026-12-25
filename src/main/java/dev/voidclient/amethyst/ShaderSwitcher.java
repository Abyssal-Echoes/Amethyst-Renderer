package dev.voidclient.amethyst;

import static dev.voidclient.amethyst.AmethystSettingsScreen.*;
import static com.mojang.blaze3d.platform.InputConstants.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Small, non-pausing pack chooser. The title key rebinds the popup itself. */
final class ShaderSwitcher extends Screen {
    private static final int ROW = 24;
    private final Screen parent;
    private final List<String> names = new ArrayList<>();
    private int first, cursor, capture = -1;
    private String error;
    private boolean keys;

    ShaderSwitcher(Screen parent) {
        super(Component.literal("Shader packs"));
        this.parent = parent;
        names.add(ShaderShortcuts.MENU);
        names.add(null);
        names.addAll(ShaderPacks.available());
        cursor = Math.max(1, names.indexOf(ShaderPacks.selected()));
        keys = parent != null;
    }

    private int rows() { return Math.clamp((height - 72) / ROW, 1, Math.min(9, names.size() - 1)); }
    private int right() { return Math.min(width - 6, width / 2 + 166); }
    private int top() { return (height - rows() * ROW - 60) / 2; }

    @Override protected void init() { reveal(); }
    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }
    @Override public Component getNarrationMessage() {
        return Component.literal((capture >= 0 ? "Press a key for " : "Shader packs. ") +
            ShaderShortcuts.label(names.get(cursor)) + " " + ShaderShortcuts.keyLabel(names.get(cursor)));
    }

    private void reveal() {
        first = Math.clamp(first, Math.max(1, cursor - rows() + 1), Math.max(1, cursor));
        first = Math.min(first, names.size() - rows());
    }

    @Override public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float tick) {
        int r = right(), l = width - r, y = top(), bottom = y + 60 + rows() * ROW;
        g.fill(0, 0, width, height, 0x58090613);
        rounded(g, l - 1, y - 1, r + 1, bottom + 1, PANEL_EDGE);
        rounded(g, l, y, r, bottom, PANEL);
        CrystalIcon.draw(g, l + 6, y + 2, 28);
        g.text(font, "Shader packs", l + 38, y + 12, TEXT, false);
        for (int i = -1; i < rows(); i++) {
            int index = i == -1 ? 0 : first + i, row = i == -1 ? y + 5 : y + 33 + i * ROW;
            String name = names.get(index);
            boolean hover = mx >= l + 6 && mx < r - 6 && my >= row && my < row + 22;
            boolean selected = Objects.equals(name, ShaderPacks.selected());
            boolean focus = index == cursor;
            if (index != 0) {
                rounded(g, l + 6, row, r - 6, row + 22, selected ? 0xff402a60 : focus || hover ? CARD_HOVER : CARD);
                if (selected) g.fill(l + 6, row + 2, l + 9, row + 20, ACCENT);
                if (focus && !keys) g.fill(l + 10, row + 21, r - 67, row + 22, ACCENT);
                g.text(font, font.plainSubstrByWidth(ShaderShortcuts.label(name), r - l - 86),
                    l + 15, row + 7, selected ? ACCENT_LIGHT : TEXT, false);
            }
            boolean hot = capture == index || (keys && focus) || (hover && mx >= r - 66);
            rounded(g, r - 65, row + 2, r - 9, row + 20, hot ? ACCENT : CONTROL);
            String key = ShaderShortcuts.keyLabel(name);
            key = capture == index ? "Press key" : key.isEmpty() ? "Bind" : font.plainSubstrByWidth(key, 51);
            g.text(font, key, r - 37 - font.width(key) / 2, row + 7, hot ? SIDEBAR : TEXT, false);
        }
        if (names.size() - 1 > rows()) {
            int track = rows() * ROW - 2, handle = Math.max(6, track * rows() / (names.size() - 1));
            int pos = y + 33 + (track - handle) * (first - 1) / (names.size() - 1 - rows());
            g.fill(r - 4, pos, r - 2, pos + handle, ACCENT);
        }
        String help = error != null ? error : capture >= 0 ? "Delete to unbind    Esc to cancel"
            : "Enter to " + (keys ? "bind" : "apply") + "    Tab to " + (keys ? "select" : "bind") + "    Esc to close";
        g.text(font, font.plainSubstrByWidth(help, r - l - 18), l + 10, bottom - 17, error != null ? WARN : MUTED, false);
    }

    private void choose(boolean binding) {
        if (binding || cursor == 0) {
            keys = true;
            capture = cursor;
            error = null;
        } else {
            ShaderPacks.select(names.get(cursor));
            onClose();
        }
    }

    @Override public boolean mouseClicked(MouseButtonEvent event, boolean twice) {
        error = null;
        capture = -1;
        double x = event.x(), y = event.y() - top();
        int r = right(), l = width - r;
        if (x < l || x >= r || y < 0 || y >= rows() * ROW + 60) { onClose(); return true; }
        if (y >= 5 && y < 27 && x >= r - 66) { cursor = 0; choose(true); }
        if (y >= 33 && y < 33 + rows() * ROW && x >= l + 6 && x < r - 6) {
            cursor = first + (int) (y - 33) / ROW;
            choose(x >= r - 66 || event.button() == MOUSE_BUTTON_RIGHT);
        }
        return true;
    }

    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (capture < 0) {
            first = Math.clamp(first - (int) Math.signum(dy), 1, names.size() - rows());
            cursor = Math.clamp(cursor, first, first + rows() - 1);
        }
        return true;
    }

    @Override public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        error = null;
        if (capture >= 0) {
            if (key != KEY_ESCAPE) error = ShaderShortcuts.bind(minecraft, names.get(capture), event);
            if (error == null) capture = -1;
        } else if (key == KEY_UP || key == KEY_DOWN) {
            int start = keys ? 0 : 1;
            cursor = start + Math.floorMod(cursor - start + (key == KEY_UP ? -1 : 1), names.size() - start);
            reveal();
        } else if (key == KEY_TAB || key == KEY_RIGHT || key == KEY_LEFT) {
            keys = key == KEY_RIGHT || (key == KEY_TAB && !keys);
            if (!keys && cursor == 0) cursor = first;
        } else if (key == KEY_RETURN || key == KEY_NUMPADENTER || key == KEY_SPACE) {
            choose(keys);
        } else if (key == KEY_ESCAPE || ShaderShortcuts.isMenuKey(key)) onClose();
        else return super.keyPressed(event);
        return true;
    }
}
