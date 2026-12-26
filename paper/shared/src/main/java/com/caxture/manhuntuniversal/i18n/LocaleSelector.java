package com.caxture.manhuntuniversal.i18n;

import com.caxture.manhuntuniversal.common.LanguageCodes;
import java.util.Locale;

public final class LocaleSelector {
    private LocaleSelector() {
    }

    public static SupportedLanguage select(Locale locale) {
        return locale != null && LanguageCodes.isChinese(locale.getLanguage())
                ? SupportedLanguage.ZH_CN
                : SupportedLanguage.EN_US;
    }
}
