package com.caxture.manhuntuniversal.command;

import com.caxture.manhuntuniversal.config.ConfigurationValues;
import com.caxture.manhuntuniversal.config.PlayerStartPositions;
import com.caxture.manhuntuniversal.config.RunnerStructureUnlockTimes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Presentation order is independent of storage and extension registration order. */
final class ConfigLayout {
    private static final List<Section> CORE = List.of(
            core("teams", "runner-count", "force-random-roles", "hide-role-assignments"),
            core("game", "enable-recover", "reset-players-at-start", "hunter-start-wait-seconds", PlayerStartPositions.KEY),
            core("tracking", "runner-compass-enabled", "hunter-compass-enabled", RunnerStructureUnlockTimes.CONFIG_KEY,
                    "tracking-distance-refresh-seconds", "tracking-retarget-distance-blocks",
                    "tracking-retarget-cooldown-seconds", "tracking-search-radius-blocks"),
            core("world", "nether-coordinate-scale", "prevent-nether-portal-destruction",
                    "allow-blaze-spawner-break", "disable-piglin-brutes", "hunter-end-restriction-enabled",
                    "ender-dragon-health-percent", "optimize-dragon-perching", "ender-pearl-damage", "fix-spear-bugs"),
            core("drops", "ore-fortune-level", "blaze-rod-looting-level", "adjust-piglin-bartering"),
            core("display", "show-chat-prefix", ConfigurationValues.LOCATOR_KEY));

    record Section(String id, boolean extension, List<String> keys) {}

    private ConfigLayout() {}

    private static Section core(String id, String... keys) {
        return new Section(id, false, List.of(keys));
    }

    static List<Section> sections(Iterable<String> roots) {
        var remaining = new LinkedHashSet<String>();
        Map<String, List<String>> extensions = new LinkedHashMap<>();
        for (String key : roots) {
            int colon = key.indexOf(':');
            if (colon < 0) remaining.add(key);
            else extensions.computeIfAbsent(key.substring(0, colon), ignored -> new ArrayList<>()).add(key);
        }
        var result = new ArrayList<Section>();
        for (var group : CORE) {
            var keys = group.keys.stream().filter(remaining::remove).toList();
            if (!keys.isEmpty()) result.add(new Section(group.id, false, keys));
        }
        if (!remaining.isEmpty()) result.add(new Section("other", false, List.copyOf(remaining)));
        extensions.forEach((id, keys) -> result.add(new Section(id, true, List.copyOf(keys))));
        return result;
    }
}
