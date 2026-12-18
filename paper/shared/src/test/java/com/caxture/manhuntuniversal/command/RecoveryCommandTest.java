package com.caxture.manhuntuniversal.command;

import com.caxture.manhuntuniversal.config.BooleanConfigKey;
import com.caxture.manhuntuniversal.i18n.LanguageTemplateResolver;
import com.caxture.manhuntuniversal.i18n.MessageTemplateValidator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryCommandTest {
    @Test void onlyOmittingTheCountdownRequestsImmediateResume() {
        var accepted = new ArrayList<Integer>();
        var errors = new ArrayList<String>();
        for (String subcommand : List.of("recover", "start")) {
            MhuCommand.withCountdown(new String[]{subcommand}, errors::add, accepted::add);
            MhuCommand.withCountdown(new String[]{subcommand, "1"}, errors::add, accepted::add);
            MhuCommand.withCountdown(new String[]{subcommand, "60"}, errors::add, accepted::add);
        }
        assertEquals(List.of(0, 1, 60, 0, 1, 60), accepted);
        assertTrue(errors.isEmpty());
    }

    @Test void invalidCountdownNeverStartsRecovery() {
        var accepted = new ArrayList<Integer>();
        var errors = new ArrayList<String>();
        for (String seconds : List.of("0", "-1", "61", "1.5", "abc", "2147483648")) {
            MhuCommand.withCountdown(new String[]{"recover", seconds}, errors::add, accepted::add);
        }
        MhuCommand.withCountdown(new String[]{"recover", "5", "10"}, errors::add, accepted::add);
        assertTrue(accepted.isEmpty());
        assertEquals(List.of("game.start.countdown-out-of-range", "game.start.countdown-out-of-range",
                "game.start.countdown-out-of-range", "game.start.countdown-not-integer",
                "game.start.countdown-not-integer", "game.start.countdown-not-integer", "command.usage"), errors);
    }

    @Test void recoveryDefaultsAndLocalizedHelpMatchBothLanguages() throws Exception {
        assertFalse(BooleanConfigKey.ENABLE_RECOVER.defaultValue());
        assertEquals(false, resource("config.yml").get("enable-recover"));
        var english = resource("lang/en_us.yml");
        for (var language : List.of(english, resource("lang/zh_cn.yml"))) {
            var external = new YamlConfiguration();
            external.set("command.usage", "{prefix}/rmh start");
            String usage = LanguageTemplateResolver.resolve(external, language, english, "command.usage", key -> {});
            assertTrue(usage.contains("/mhu ") && usage.contains("recover [1-60"));
            assertEquals("{prefix}/rmh start", external.getString("command.usage"));
            assertFalse(language.getString("config.name.enable-recover", "").isBlank());
            assertEquals(Set.of("prefix", "phase", "detail", "latest", "bytes", "skips"),
                    MessageTemplateValidator.placeholders(language.getString("recovery.status", "")));
            assertEquals(Set.of("prefix", "reason"),
                    MessageTemplateValidator.placeholders(language.getString("recovery.error", "")));
            for (String key : List.of("accepted", "resumed")) {
                assertEquals(Set.of("prefix"), MessageTemplateValidator.placeholders(language.getString("recovery." + key, "")));
            }
            for (String phase : List.of("disabled", "ready", "unavailable", "recording", "preparing",
                    "restoring", "frozen", "failed", "finishing")) {
                assertFalse(language.getString("recovery.phase." + phase, "").isBlank(), phase);
            }
        }
    }

    private static YamlConfiguration resource(String name) throws Exception {
        try (var stream = RecoveryCommandTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull(stream, name);
            var yaml = new YamlConfiguration();
            yaml.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
            return yaml;
        }
    }
}
