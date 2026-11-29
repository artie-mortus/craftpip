package com.craftpip.compat;

import com.craftpip.ui.PipBrowserScreen;
import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/**
 * Optional Mod Menu integration. Only loaded by Fabric when Mod Menu is installed.
 */
public final class CraftPipModMenu implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return PipBrowserScreen::openSettings;
    }
}
