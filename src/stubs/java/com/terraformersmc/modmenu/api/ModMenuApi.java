package com.terraformersmc.modmenu.api;

/** Compile-time copy of Mod Menu's entrypoint interface. Not shipped: Mod Menu provides the real one. */
public interface ModMenuApi {
    default ConfigScreenFactory<?> getModConfigScreenFactory() {
        return parent -> null;
    }
}
