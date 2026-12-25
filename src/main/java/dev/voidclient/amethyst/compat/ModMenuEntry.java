package dev.voidclient.amethyst.compat;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import dev.voidclient.amethyst.AmethystSettingsScreen;

/** Opens the settings screen from Mod Menu's list. Fabric Loader only loads this when Mod Menu is installed. */
public final class ModMenuEntry implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return AmethystSettingsScreen::new;
    }
}
