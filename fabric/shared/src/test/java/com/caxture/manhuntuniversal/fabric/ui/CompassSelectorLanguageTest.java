package com.caxture.manhuntuniversal.fabric.ui;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.caxture.manhuntuniversal.fabric.ui.CompassSelectorLanguage.*;
import static org.junit.jupiter.api.Assertions.*;

class CompassSelectorLanguageTest {
    @Test void detectsChineseWhenOnlyOneSourceIdentifiesIt() {
        for (String code : List.of("zh", "zh_cn", "ZH-TW", "zh_Hant_HK", "zho-Hans_CN",
                "zho-Hant_HK", "zho-Hant_TW", " chi-CN ")) {
            assertEquals(CHINESE, select(code, "en_us", "en_us"));
            assertEquals(CHINESE, select("eng_US", code, "en_us"));
            assertEquals(CHINESE, select("language.code", "en_us", code));
        }
    }

    @Test void retainsEnglishFallbackAndReevaluatesOnNextOpen() {
        assertEquals(ENGLISH, select(null, null, null));
        assertEquals(ENGLISH, select("zhx", "en_us", "chinese"));
        assertEquals(CHINESE, select("zho-Hans_CN", null, null));
        assertEquals(ENGLISH, select("deu_DE", "de_de", "de_de"));
    }

    @Test void bothBundledDictionariesContainTheFallbackForEachTitle() throws Exception {
        for (String locale : List.of("en_us", "zh_cn")) {
            String path = "/assets/randomanhunt/lang/" + locale + ".json";
            try (var input = getClass().getResourceAsStream(path)) {
                assertNotNull(input, path);
                var json = JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8)).getAsJsonObject();
                for (var language : values()) {
                    assertEquals(language.fallback(),json.get(language.titleKey()).getAsString());
                }
            }
        }
    }
}
