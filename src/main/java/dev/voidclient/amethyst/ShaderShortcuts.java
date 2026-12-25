package dev.voidclient.amethyst;

import static com.mojang.blaze3d.platform.InputConstants.*;

import com.mojang.blaze3d.platform.InputConstants;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.slf4j.LoggerFactory;

/** One keyboard key per shader pack, shared across worlds. */
public final class ShaderShortcuts {
    static final String MENU = ":switcher";
    private static final String OFF = ":off";
    private static final Properties keys = new Properties();
    private static final Path FILE = FabricLoader.getInstance().getConfigDir()
        .resolve("amethyst-shader-keys.properties");

    static {
        keys.setProperty(MENU, String.valueOf(KEY_F8));
        if (Files.isRegularFile(FILE)) {
            try (var in = Files.newBufferedReader(FILE)) {
                keys.load(in);
            } catch (IOException | IllegalArgumentException e) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Cannot read shader shortcuts", e);
            }
        }
    }

    private static int key(String name) {
        try {
            return Integer.parseInt(keys.getProperty(name == null ? OFF : name, "-1"));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static String label(String name) {
        if (name == null) return "Off";
        if (MENU.equals(name)) return "Quick switch";
        return name.regionMatches(true, name.length() - 4, ".zip", 0, 4) ? name.substring(0, name.length() - 4) : name;
    }

    static String keyLabel(String name) {
        int value = key(name);
        return value < KEY_A || value >= KEY_LCONTROL ? ""
            : InputConstants.Type.KEYBOARD.getOrCreate(value).getDisplayName().getString();
    }

    static boolean isMenuKey(int code) { return code >= 0 && code == key(MENU); }

    static String menuKey() {
        return keyLabel(MENU);
    }

    private static boolean inUse(Minecraft client, KeyEvent event) {
        for (var mapping : client.options.keyMappings) if (mapping.matches(event)) return true;
        return false;
    }

    static String bind(Minecraft client, String pack, KeyEvent event) {
        int value = event.key();
        boolean clear = value == KEY_BACKSPACE || value == KEY_DELETE;
        String id = pack == null ? OFF : pack;
        if (!clear) {
            if (value < KEY_A || value >= KEY_LCONTROL || value == KEY_F3
                    || inUse(client, event)) return "Key in use. Choose another.";
            for (String name : keys.stringPropertyNames()) {
                if (name.equals(id) || key(name) != value) continue;
                if (!MENU.equals(name) && !OFF.equals(name) && !ShaderPacks.available().contains(name)) {
                    keys.remove(name);
                    continue;
                }
                return "Already bound to " + label(OFF.equals(name) ? null : name);
            }
        }
        Object old = clear ? keys.remove(id) : keys.setProperty(id, String.valueOf(value));
        try (var out = Files.newBufferedWriter(FILE)) {
            keys.store(out, "Amethyst shader shortcuts");
            return null;
        } catch (IOException e) {
            if (old == null) keys.remove(id); else keys.put(id, old);
            return "Could not save shortcuts";
        }
    }

    public static boolean handle(Minecraft client, int action, KeyEvent event) {
        if (action != PRESS || client.level == null || client.gui.screen() != null
                || !client.isWindowActive() || event.key() < KEY_A
                || (event.modifiers() & (MOD_SHIFT | MOD_CONTROL | MOD_ALT | MOD_SUPER)) != 0
                || isKeyDown(KEY_F3)) return false;
        for (var name : keys.stringPropertyNames()) {
            if (key(name) != event.key()) continue;
            if (inUse(client, event)) return false;
            if (MENU.equals(name)) client.gui.setScreen(new ShaderSwitcher(null));
            else if (OFF.equals(name)) ShaderPacks.select(null);
            else if (ShaderPacks.available().contains(name)) ShaderPacks.select(name);
            else return false;
            return true;
        }
        return false;
    }
}
