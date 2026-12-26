package com.caxture.manhuntuniversal.i18n;

import org.bukkit.configuration.file.YamlConfiguration;

import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public final class LanguageTemplateResolver {
    private static final Set<String> COMMAND_USAGE_KEYS = Set.of(
            "command.usage", "game.start.usage", "config.usage", "team.usage", "config.structure-unlock-usage");
    private static final Pattern LEGACY_COMMAND_ROOT = Pattern.compile(
            "(?<![a-z0-9_./-])/(?:[a-z0-9_.-]+:)?rmh(?![a-z0-9_./:-])", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGACY_FORMATTING = Pattern.compile("§[0-9a-fk-orx]", Pattern.CASE_INSENSITIVE);

    // Existing installations have copies of the old defaults. Preserve custom wording on disk and in chat.
    private static boolean previousConfigDefault(String key, String text) {
        return switch (key) {
            case "config.header" -> text.equals("{prefix}§f配置项：") || text.equals("{prefix}§fConfiguration:");
            case "config.entry" -> text.equals("§7- §e{key}§7 ： §f{value}") || text.equals("§7- §e{key}§7 = §f{value}");
            case "config.name.ore-fortune-level" -> text.equals("矿物爆率提高等级 (0~5)") || text.equals("Virtual ore Fortune level");
            case "config.name.tracking-retarget-distance-blocks" -> text.equals("重新定位移动距离") || text.equals("Retarget distance");
            case "config.name.tracking-retarget-cooldown-seconds" -> text.equals("重新定位冷却时间") || text.equals("Retarget cooldown");
            case "config.name.tracking-search-radius-blocks" -> text.equals("结构搜索半径") || text.equals("Structure search radius");
            case "config.name.blaze-rod-looting-level" -> text.equals("烈焰棒爆率提高等级 (0~5)");
            case "config.name.adjust-piglin-bartering" -> text.equals("猪灵交易爆率提高");
            case "config.name.hunter-end-restriction-enabled" -> text.equals("速通者进入末地前 禁止猎人与末地传送门交互");
            default -> false;
        };
    }

    private LanguageTemplateResolver() {
    }
    public static String extension(YamlConfiguration external, String key, String english, String localized) {
        Object value=external.get(key);
        return value instanceof String candidate && !previousConfigDefault(key, candidate)
                && MessageTemplateValidator.samePlaceholders(candidate,english) ? candidate : localized;
    }

    public static String resolve(
            YamlConfiguration external,
            YamlConfiguration builtInLanguage,
            YamlConfiguration builtInEnglish,
            String key,
            Consumer<String> warning
    ) {
        Object englishRaw = builtInEnglish.get(key);
        if (!(englishRaw instanceof String english)) {
            warning.accept(key);
            return key;
        }

        String localized = english;
        Object localizedRaw = builtInLanguage.get(key);
        if (localizedRaw instanceof String candidate
                && MessageTemplateValidator.samePlaceholders(candidate, english)) {
            localized = candidate;
        } else {
            warning.accept(key);
        }

        Object externalRaw = external.get(key);
        // Older language packs predate the grouped view. Missing layout labels use bundled defaults.
        if (externalRaw == null && (key.startsWith("config.category.") || key.startsWith("config.unlock.")
                || key.equals("config.section") || key.equals("config.expand") || key.equals("config.disabled"))) {
            return localized;
        }
        if (externalRaw instanceof String value && previousConfigDefault(key, value)) return localized;
        if (externalRaw instanceof String candidate
                && MessageTemplateValidator.samePlaceholders(candidate, english)
                && !(COMMAND_USAGE_KEYS.contains(key)
                && LEGACY_COMMAND_ROOT.matcher(LEGACY_FORMATTING.matcher(candidate).replaceAll("")).find())) {
            return candidate;
        }
        warning.accept(key);
        return localized;
    }
}
