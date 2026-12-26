package com.caxture.manhuntuniversal.common;

import java.util.Locale;

/** Minecraft uses both resource IDs (zh_cn) and language tags (zho-Hans_CN). */
public final class LanguageCodes {
    private LanguageCodes() {}

    public static boolean isChinese(String code) {
        if (code == null) return false;
        String normalized = code.strip().replace('-', '_').toLowerCase(Locale.ROOT);
        int separator = normalized.indexOf('_');
        String language = separator < 0 ? normalized : normalized.substring(0, separator);
        return language.equals("zh") || language.equals("zho") || language.equals("chi");
    }
}
