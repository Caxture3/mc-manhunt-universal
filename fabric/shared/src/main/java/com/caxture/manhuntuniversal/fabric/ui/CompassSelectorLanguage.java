package com.caxture.manhuntuniversal.fabric.ui;

import com.caxture.manhuntuniversal.common.LanguageCodes;

public enum CompassSelectorLanguage {
    CHINESE("zh", "选择追踪目标"),
    ENGLISH("en", "Select Tracking Target");

    private final String key;
    private final String fallback;

    CompassSelectorLanguage(String suffix, String fallback) {
        this.key = "randomanhunt.tracking_selector.title." + suffix;
        this.fallback = fallback;
    }

    // Some clients report the default English selection while displaying Chinese resources.
    public static CompassSelectorLanguage select(String loaded, String selected, String configured) {
        return LanguageCodes.isChinese(loaded) || LanguageCodes.isChinese(selected)
                || LanguageCodes.isChinese(configured) ? CHINESE : ENGLISH;
    }

    public String titleKey() { return key; }
    public String fallback() { return fallback; }

    public static String titleKey(String locale) {
        return select(locale, null, null).titleKey();
    }
}
