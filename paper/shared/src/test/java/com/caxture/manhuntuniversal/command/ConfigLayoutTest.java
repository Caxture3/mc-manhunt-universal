package com.caxture.manhuntuniversal.command;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.config.*;
import com.caxture.manhuntuniversal.config.ConfigurationService;
import com.caxture.manhuntuniversal.extension.OwnedRegistry;
import com.caxture.manhuntuniversal.extension.config.ConfigurationRegistryService;
import com.caxture.manhuntuniversal.extension.config.CoreConfigurationBindings;
import com.caxture.manhuntuniversal.extension.text.TextRegistryService;
import com.caxture.manhuntuniversal.i18n.LanguageService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConfigLayoutTest {
    private static final String UNLOCK = "runner-structure-tracker-unlock-time";
    private final List<Component> lines = new ArrayList<>();
    private final ExtensionRegistration owner = new ExtensionRegistration() {
        public String id() { return "test:layout"; }
        public Set<ControlDomain> controls() { return Set.of(); }
        public boolean active() { return true; }
        public void close() {}
    };
    private final OwnedRegistry owned = new OwnedRegistry(() -> {}, () -> null, ignored -> true, error -> fail(error));
    private final ConfigurationRegistryService registry = new ConfigurationRegistryService(owned, ignored -> {});
    private final TextRegistryService texts = new TextRegistryService(owned);
    private RegistryConfigCommands commands;
    @TempDir Path folder;

    @BeforeEach void setup() throws Exception {
        Files.createDirectories(folder.resolve("lang"));
        for (String file : List.of("config.yml", "lang/zh_cn.yml", "lang/en_us.yml")) {
            try (var in = getClass().getResourceAsStream("/" + file)) {
                Files.copy(Objects.requireNonNull(in), folder.resolve(file));
            }
        }
        Path chinese = folder.resolve("lang/zh_cn.yml");
        Files.writeString(chinese, Files.readString(chinese)
                .replace("矿物时运等级（0~10）", "矿物爆率提高等级 (0~5)")
                .replace("  §7▸ §e{key}§7 = §f{value}", "§7- §e{key}§7 ： §f{value}"));
        Plugin plugin = (Plugin) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLogger" -> Logger.getAnonymousLogger();
                    case "getDataFolder" -> folder.toFile();
                    case "getResource" -> getClass().getResourceAsStream("/" + args[0]);
                    default -> throw new AssertionError(method.getName());
                });
        var language = new LanguageService(plugin, () -> true);
        new CoreConfigurationBindings(new ConfigurationService(plugin), registry, key -> language.localized("config.name." + key));
        language.extensions(texts, null);
        commands = new RegistryConfigCommands(registry, language);
    }

    private String run(Locale locale, String... args) {
        lines.clear();
        UUID id = UUID.randomUUID();
        var sender = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{locale == null ? CommandSender.class : Player.class}, (proxy, method, params) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "locale" -> locale;
                    case "hasPermission" -> true;
                    case "sendMessage" -> { lines.add((Component) params[0]); yield null; }
                    default -> throw new AssertionError(method.getName());
                });
        commands.handle(sender, args);
        return lines.stream().map(ConfigLayoutTest::plain).collect(java.util.stream.Collectors.joining("\n"));
    }

    private static String plain(Component line) {
        return LegacyComponentSerializer.legacySection().serialize(line).replaceAll("§.", "");
    }

    private Component line(String containing) {
        return lines.stream().filter(item -> plain(item).contains(containing)).findFirst().orElseThrow();
    }

    @Test void allSettingsOnceAndOldDefaultsUpgradeWithoutEditingFiles() throws Exception {
        var keys = registry.list().stream().map(ConfigSnapshot::key).toList();
        var groups = ConfigLayout.sections(keys);
        assertEquals(List.of("teams", "game", "tracking", "world", "drops", "display"),
                groups.stream().map(ConfigLayout.Section::id).toList());
        assertEquals(keys.stream().sorted().toList(), groups.stream().flatMap(g -> g.keys().stream()).sorted().toList());
        String chat = run(null, "config");
        assertEquals(keys.size() + 7, lines.size());
        assertTrue(chat.contains("▸ 矿物时运等级（0~10） = 0"), chat);
        assertTrue(chat.contains("玩家开局位置 [展开]  /mhu config player-start-pos"));
        assertFalse(chat.contains("世界出生点"));
        assertFalse(chat.contains("trial_chambers"));
        assertTrue(Files.readString(folder.resolve("lang/zh_cn.yml")).contains("矿物爆率提高等级 (0~5)"));
        assertTrue(LegacyComponentSerializer.legacySection().serialize(line("强制随机分配角色")).contains("§cfalse"));
        assertTrue(LegacyComponentSerializer.legacySection().serialize(line("开局重置玩家")).contains("§atrue"));
    }

    @Test void spearFixIsGlobalEnabledByDefaultAndCanBeSwitchedOff() {
        String key = "fix-spear-bugs";
        var value = registry.find(key).orElseThrow();
        assertEquals(ConfigTiming.IMMEDIATE,value.timing());
        assertEquals(true,value.effectiveValue());
        assertTrue(value.booleanValue());
        assertTrue(run(Locale.SIMPLIFIED_CHINESE,"config").contains("长矛 Bug 修复"));
        run(null,"config",key,"false");
        assertEquals(false,registry.find(key).orElseThrow().effectiveValue());
    }

    @Test void endCombatSettingsAreGroupedEditableAndRunningOnly() {
        var group = ConfigLayout.sections(registry.list().stream().map(ConfigSnapshot::key).toList())
                .stream().filter(g -> g.id().equals("world")).findFirst().orElseThrow();
        var health = "ender-dragon-health-percent";
        var perching = "optimize-dragon-perching";
        var pearl = "ender-pearl-damage";
        for (String key : List.of(health,perching,pearl)) {
            assertTrue(group.keys().contains(key));
            assertEquals(ConfigTiming.RUNNING_ONLY,registry.find(key).orElseThrow().timing());
        }
        run(Locale.SIMPLIFIED_CHINESE,"config");
        assertEquals(ClickEvent.suggestCommand("/mhu config " + health + " "),line("末影龙血量").clickEvent());
        assertEquals(ClickEvent.suggestCommand("/mhu config " + pearl + " "),line("末影珍珠落地伤害").clickEvent());
        assertTrue(registry.find(perching).orElseThrow().booleanValue());
        // The unit-test Adventure runtime has no Paper callback provider.
        assertNotNull(line("末影龙栖息优化").clickEvent());
        assertNotEquals(ClickEvent.suggestCommand("/mhu config " + perching + " "),line("末影龙栖息优化").clickEvent());
        assertEquals(4.0,registry.find(pearl).orElseThrow().effectiveValue());
        run(null,"config",pearl,"2.5");
        assertEquals(2.5,registry.find(pearl).orElseThrow().effectiveValue());
        run(null,"config",health,"150");
        assertEquals(150,registry.find(health).orElseThrow().effectiveValue());
        run(null,"config",perching,"true");
        assertEquals(true,registry.find(perching).orElseThrow().effectiveValue());
        for (String bad : List.of("NaN","Infinity","-1","1025")) run(null,"config",pearl,bad);
        for (String bad : List.of("0","501","0.5")) run(null,"config",health,bad);
        assertEquals(2.5,registry.find(pearl).orElseThrow().effectiveValue());
        assertEquals(150,registry.find(health).orElseThrow().effectiveValue());
    }

    @Test void playerActionsOpenEditorsAndPreserveLeafCommands() {
        String chat = run(Locale.US, "config");
        assertTrue(chat.contains("Teams and roles"), chat);
        assertEquals(ClickEvent.runCommand("/mhu config player-start-pos"), line("Player start positions").clickEvent());
        assertEquals(ClickEvent.runCommand("/mhu config " + UNLOCK), line("Runner structure tracker").clickEvent());
        assertEquals(ClickEvent.suggestCommand("/mhu config runner-count "), line("Speedrunner count").clickEvent());
        assertNotNull(line("Speedrunner count").hoverEvent());
        String expanded = run(Locale.SIMPLIFIED_CHINESE, "config", UNLOCK);
        assertTrue(expanded.contains("下界要塞 = 0"), expanded);
        assertTrue(expanded.contains("试炼密室 = -1（禁用）"), expanded);
        assertEquals(5, lines.size());
        assertEquals(ClickEvent.suggestCommand("/mhu config " + UNLOCK + ".trial_chambers "), line("试炼密室").clickEvent());
        assertEquals(ClickEvent.suggestCommand("/mhu config " + UNLOCK + ".village "), lines.getFirst().clickEvent());
        assertTrue(run(null, "config", "player-start-pos").contains("世界出生点 ✓"));
    }

    @Test void categoryGroupingDoesNotHideLocksOrOverrides() {
        registry.lock(owner, "player-start-pos", 1, "test lock").value().orElseThrow();
        registry.override(owner, "runner-count", ignored -> 2, 1).value().orElseThrow();
        run(null, "config");
        assertTrue(plain(line("玩家开局位置")).contains("test lock"));
        String expected = "▸ 速通者人数 = 2 （保存值：1）";
        assertEquals(expected, plain(line("速通者人数")).strip());
        assertEquals(expected, run(null, "config", "runner-count").strip());
    }

    private void register(String key) {
        assertTrue(registry.register(owner, new ConfigDefinition<>(key, LocalizedText.of(key), LocalizedText.of(""),
                1, ConfigTypes.integers(0, 10), new ConfigStorage<Integer>() {
                    public Integer read() { return 1; }
                    public boolean save(Integer value) { return true; }
                }, ConfigTiming.IMMEDIATE, "")).successful());
    }

    @Test void extensionsGroupByNamespaceWithOptionalLocalizedHeading() {
        register("mau:first");
        register("other:third");
        register("mau:second");
        String chat = run(null, "config");
        assertEquals(1, chat.lines().filter(line -> line.contains("扩展 · MAU")).count());
        assertTrue(chat.indexOf("mau:second") < chat.indexOf("扩展 · OTHER"));
        var handle = texts.register(owner, "mau:config.category", LocalizedText.bilingual("Custom", "自定义玩法"))
                .value().orElseThrow();
        assertTrue(run(null, "config").contains("扩展 · 自定义玩法"));
        assertTrue(run(Locale.US, "config").contains("Extension · Custom"));
        handle.close();
        assertTrue(run(null, "config").contains("扩展 · MAU"));
    }
}
