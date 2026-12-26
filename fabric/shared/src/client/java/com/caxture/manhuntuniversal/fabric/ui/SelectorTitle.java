package com.caxture.manhuntuniversal.fabric.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

final class SelectorTitle {
    private SelectorTitle() {}

    static Component create() {
        Minecraft client = Minecraft.getInstance();
        var language = CompassSelectorLanguage.select(
                Language.getInstance().getOrDefault("language.code", ""),
                client.getLanguageManager().getSelected(), client.options.languageCode);
        return Component.translatableWithFallback(language.titleKey(), language.fallback());
    }
}
