package com.caxture.manhuntuniversal.i18n;

import java.util.Locale;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class LocaleSelectorTest {
    @Test void recognizesChineseClientTagsForServerProvidedMenuText() {
        for (String locale : new String[]{"zh", "zh-CN", "zh-TW", "zho-Hans-CN", "zho-Hant-HK", "chi-CN"}) {
            assertEquals(SupportedLanguage.ZH_CN, LocaleSelector.select(Locale.forLanguageTag(locale)));
        }
        assertEquals(SupportedLanguage.EN_US, LocaleSelector.select(Locale.US));
        assertEquals(SupportedLanguage.EN_US, LocaleSelector.select(null));
    }
}
