package com.caxture.manhuntuniversal.config;

import com.caxture.manhuntuniversal.api.ControlDomain;
import com.caxture.manhuntuniversal.api.ExtensionRegistration;
import com.caxture.manhuntuniversal.api.LocalizedText;
import com.caxture.manhuntuniversal.api.config.ConfigTiming;
import com.caxture.manhuntuniversal.extension.OwnedRegistry;
import com.caxture.manhuntuniversal.extension.config.ConfigurationRegistryService;
import com.caxture.manhuntuniversal.extension.config.CoreConfigurationBindings;
import com.caxture.manhuntuniversal.protocol.LocatorBarStyle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static com.caxture.manhuntuniversal.protocol.LocatorBarStyle.*;
import static org.junit.jupiter.api.Assertions.*;

class LocatorBarStyleTest {
    private static final String KEY = "bar-locator-style";
    @TempDir Path directory;
    private final ExtensionRegistration owner = new ExtensionRegistration() {
        public String id() { return "test:locator"; }
        public Set<ControlDomain> controls() { return Set.of(); }
        public boolean active() { return true; }
        public void close() {}
    };

    private ConfigurationService config(AtomicFileWriter writer) {
        return new ConfigurationService(directory.resolve("config.yml").toFile(), writer, Logger.getAnonymousLogger());
    }

    private ConfigurationRegistryService install(ConfigurationService service) {
        var owned = new OwnedRegistry(() -> {}, () -> null, token -> token == owner, error -> fail(error));
        var registry = new ConfigurationRegistryService(owned, ignored -> {});
        new CoreConfigurationBindings(service, registry, LocalizedText::of);
        return registry;
    }

    @Test void commandAndWorldRule() {
        var service = config(new AtomicFileWriter());
        var registry = install(service);
        assertEquals(HEAD, service.locatorStyle());
        assertEquals(ConfigTiming.IMMEDIATE, registry.find(KEY).orElseThrow().timing());
        assertEquals(List.of("hidden", "color", "head"), registry.complete(KEY, ""));
        assertEquals(List.of("hidden", "head"), registry.complete(KEY, "h"));
        assertThrows(IllegalArgumentException.class, () -> registry.parse(KEY, "true"));
        assertFalse(registry.updateCommand(KEY, "heads").successful());
        var warnings = new ArrayList<String>();
        assertEquals(HEAD, ConfigurationValues.fromRaw(Map.of(KEY, false), warnings::add).locatorStyle());
        assertTrue(warnings.contains(KEY));
        assertFalse(HIDDEN.enabled());
        assertTrue(COLOR.enabled());
        assertTrue(HEAD.enabled());
        for (var style : values()) {
            assertTrue(registry.updateCommand(KEY, registry.parse(KEY, style.id())).successful());
            assertEquals(style, config(new AtomicFileWriter()).locatorStyle());
            assertEquals(style, decode(style.code()));
        }
        assertEquals(COLOR, decode((byte) 99));
    }

    @Test void onlyEffectiveChangesArePublished() {
        var service = config(new AtomicFileWriter());
        var registry = install(service);
        registry.beginMatch(UUID.randomUUID());
        assertFalse(registry.frozenCoreSnapshot().containsKey(KEY));
        var updates = new ArrayList<LocatorBarStyle>();
        service.onLocatorStyleChanged(updates::add);
        assertTrue(registry.updateCommand(KEY, "hidden").successful());
        var overlay = registry.override(owner, KEY, ignored -> "head", 10).value().orElseThrow();
        assertTrue(registry.updateCommand(KEY, "color").successful());
        assertEquals(HEAD, service.matchValues().locatorStyle());
        assertEquals(COLOR, service.savedValues().locatorStyle());
        overlay.close();
        assertEquals(COLOR, service.values().locatorStyle());
        var lock = registry.lock(owner, KEY, 10, "mode").value().orElseThrow();
        assertFalse(registry.updateCommand(KEY, "hidden").successful());
        lock.close();
        assertEquals(List.of(HIDDEN, HEAD, COLOR), updates);
    }

    @Test void saveFailurePreservesLastStyle() {
        var registry = install(config(new AtomicFileWriter()));
        assertTrue(registry.updateCommand(KEY, "hidden").successful());
        var failed = config(new AtomicFileWriter((a, b) -> { throw new IOException("test"); }));
        failed.onLocatorStyleChanged(style -> fail("Unexpected sync"));
        assertFalse(install(failed).updateCommand(KEY, "head").successful());
        assertEquals(HIDDEN, failed.locatorStyle());
        assertEquals(HIDDEN, config(new AtomicFileWriter()).locatorStyle());
    }
}
