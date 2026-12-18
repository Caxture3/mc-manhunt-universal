package com.caxture.manhuntuniversal.extension;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.config.*;
import com.caxture.manhuntuniversal.api.paper.event.*;
import com.caxture.manhuntuniversal.api.recovery.*;
import com.caxture.manhuntuniversal.extension.config.ConfigurationRegistryService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryServiceTest {
    private final PaperExtensionServiceTest.Harness h = new PaperExtensionServiceTest.Harness();
    private final RecoveryService service = h.service.recovery();
    private final UUID oldId = h.session.id(), newId = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-10-25T00:00:05.123Z");
    private final List<String> calls = new ArrayList<>();

    private class Provider implements RecoveryProvider {
        final String id;
        Provider(String id) { this.id = id; }
        public RecoverySnapshot capture(RecoveryContext context) {
            assertEquals(oldId, context.oldSessionId());
            assertEquals(now, context.savedAt());
            return new RecoverySnapshot(id, 1, new byte[]{42});
        }
        public void validate(RecoveryContext context, RecoverySnapshot snapshot) {
            assertEquals(newId, context.newSessionId());
            assertArrayEquals(new byte[]{42}, snapshot.bytes());
            calls.add("validate " + id);
        }
        public void restore(RecoveryContext context, RecoverySnapshot snapshot) { calls.add("restore " + id); }
        public void undo(RecoveryContext context, RecoverySnapshot snapshot) { calls.add("undo " + id); }
    }

    private ExtensionHandle register(Provider provider) {
        var owner = h.register(provider.id, Set.of());
        return service.register(owner, 1, provider).value().orElseThrow();
    }

    private void prepare(Map<String,byte[]> data) { service.prepare(oldId, newId, now, data, 5); }

    @Test void immutableBytesAndReadOnlyStatus() {
        byte[] data = {1};
        var snapshot = new RecoverySnapshot("mode", 1, data);
        data[0] = 2;
        snapshot.bytes()[0] = 3;
        assertEquals(new RecoverySnapshot("mode", 1, new byte[]{1}), snapshot);
        assertThrows(IllegalArgumentException.class, () -> new RecoverySnapshot("mode", 0, data));
        assertTrue(h.service.capabilities().contains(Capability.RECOVERY));
        service.statusUpdate("READY", "ready", now, 100, 2);
        assertEquals(new RecoveryStatus("READY", "ready", Optional.of(now), 100, 2), service.status());
    }

    @Test void everyOwnerMustDeclareAndCannotSwitchModeOrVersion() {
        var owner = h.register("mode", Set.of());
        assertThrows(IllegalStateException.class, () -> service.capture(oldId, now));
        var handle = service.register(owner, 1, new Provider(owner.id())).value().orElseThrow();
        assertEquals(OperationStatus.CONTROL_CONFLICT, service.stateless(owner).status());
        var archive = service.capture(oldId, now);
        handle.close();
        var next = service.register(owner, 2, new Provider(owner.id())).value().orElseThrow();
        assertThrows(IllegalStateException.class, () -> service.capture(oldId, now));
        assertThrows(IllegalStateException.class, () -> prepare(archive));
        service.failed("version", false);
        next.close();
        handle = service.stateless(owner).value().orElseThrow();
        assertThrows(IllegalStateException.class, () -> prepare(archive));
        service.failed("mode", false);
        owner.close();
        assertFalse(handle.active());
        assertEquals(OperationStatus.UNREGISTERED_EXTENSION, service.stateless(owner).status());
        assertThrows(IllegalStateException.class, () -> prepare(archive));
        assertTrue(calls.isEmpty());
    }

    @Test void archiveRejectsMissingUnexpectedTruncatedOrWrongSessionBeforeProvidersRun() {
        register(new Provider("mode"));
        var archive = service.capture(oldId, now);
        var entry = archive.entrySet().iterator().next();
        var extra = new HashMap<>(archive);
        extra.put("extensions/unclaimed", new byte[0]);
        for (Map<String, byte[]> invalid : List.of(Map.<String,byte[]>of(), extra,
                Map.of(entry.getKey(), Arrays.copyOf(entry.getValue(), entry.getValue().length - 1)))) {
            assertThrows(IllegalStateException.class, () -> prepare(invalid));
            service.failed("invalid", false);
        }
        assertThrows(IllegalStateException.class, () -> service.prepare(UUID.randomUUID(), newId, now, archive, 0));
        assertTrue(calls.isEmpty());
    }

    @Test void cancellationAndThreadAndMutationGuardsApplyToEventsAndProviders() {
        var owner = h.register("mode", Set.of(ControlDomain.ROLES));
        service.register(owner, 1, new Provider(owner.id()) {
            @Override public RecoverySnapshot capture(RecoveryContext context) {
                assertEquals(OperationStatus.BUSY, service.stateless(owner).status());
                return super.capture(context);
            }
        });
        var archive = service.capture(oldId, now);
        h.listener = event -> {
            if (event instanceof MatchRecoveryPreparingEvent preparing) {
                assertEquals(5, preparing.getCountdownSeconds());
                assertEquals(OperationStatus.BUSY, h.service.roles().reroll(h.context(owner), 1).status());
                preparing.setCancelled(true);
            }
        };
        assertThrows(IllegalStateException.class, () -> prepare(archive));
        assertThrows(IllegalStateException.class, service::restore);
        service.undo();
        service.failed("cancelled", false);
        assertEquals(List.of("validate mode"), calls);
        assertFalse(assertInstanceOf(MatchRecoveryFailedEvent.class, h.events.getLast()).isRolledBack());
        h.service.recoveryBusy(true);
        assertEquals(OperationStatus.BUSY, service.stateless(owner).status());
        assertEquals(OperationStatus.BUSY, h.service.roles().reroll(h.context(owner), 1).status());
        h.service.recoveryBusy(false);
        h.mainThread = false;
        assertEquals(OperationStatus.WRONG_THREAD, service.stateless(owner).status());
        assertThrows(IllegalStateException.class, () -> service.capture(oldId, now));
    }

    @Test void replacementBetweenValidationAndApplicationCannotInheritTheAttempt() {
        var owner = h.register("mode", Set.of());
        service.stateless(owner);
        prepare(service.capture(oldId, now));
        owner.close();
        service.stateless(h.register("mode", Set.of()));
        assertThrows(IllegalStateException.class, service::restore);
    }

    @Test void providerValidationRejectsBeforeAnyRestoreAndRetainsFailureContext() {
        register(new Provider("a"));
        register(new Provider("b") {
            @Override public void validate(RecoveryContext context, RecoverySnapshot snapshot) {
                super.validate(context, snapshot);
                throw new IllegalArgumentException("Invalid mode state");
            }
        });
        var archive = service.capture(oldId, now);
        assertThrows(IllegalArgumentException.class, () -> prepare(archive));
        assertTrue(h.events.isEmpty());
        service.undo();
        service.failed("rejected", false);
        var failed = assertInstanceOf(MatchRecoveryFailedEvent.class, h.events.getFirst());
        assertEquals(new RecoveryContext(oldId, newId, now, RecoveryContext.Stage.FAILED, 5), failed.getContext().orElseThrow());
        assertEquals(List.of("validate a", "validate b"), calls);
    }

    @Test void nestedConfigurationRoundTripsExactTypesAndRejectsUnboundedDepth() throws Exception {
        var values = Map.<String,Object>of("mode:group", List.of((byte) 2, (short) 5, 6, 9L, 0.75, true, false,
                Map.of("id", "示例.任务", "targets", List.of("玩家"))));
        var archive = new RecoveryArchive(Map.of(), values);
        assertEquals(values, RecoveryArchive.decode(oldId, List.of(), archive.encode(oldId, List.of())).frozen());
        Object nested = 1;
        for (int i = 0; i < 40; i++) nested = List.of(nested);
        var invalid = new RecoveryArchive(Map.of(), Map.of("mode:group", nested));
        assertThrows(java.io.IOException.class, () -> invalid.encode(oldId, List.of()));
    }

    @Test void undoIncludesThrowingProviderInReverseAndContinuesAfterUndoFailure() {
        register(new Provider("b") {
            @Override public void restore(RecoveryContext context, RecoverySnapshot snapshot) {
                super.restore(context, snapshot);
                throw new IllegalStateException("partial");
            }
            @Override public void undo(RecoveryContext context, RecoverySnapshot snapshot) {
                super.undo(context, snapshot);
                throw new IllegalStateException("undo failed");
            }
        });
        register(new Provider("a"));
        register(new Provider("c"));
        prepare(service.capture(oldId, now));
        assertThrows(IllegalStateException.class, service::restore);
        assertThrows(IllegalStateException.class, service::restored);
        assertEquals(1, assertThrows(IllegalStateException.class, service::undo).getSuppressed().length);
        service.undo();
        service.failed("rollback failed", false);
        assertEquals(List.of("validate a", "validate b", "validate c", "restore a", "restore b", "undo b", "undo a"), calls);
    }

    @Test void frozenValuesSurviveWithoutWritingGlobalSettingsAndUndoRestoresPreviousView() throws Exception {
        var children = PaperExtensionService.class.getDeclaredField("children");
        children.setAccessible(true);
        var configs = new ConfigurationRegistryService((OwnedRegistry) children.get(h.service), ignored -> {});
        var field = PaperExtensionService.class.getDeclaredField("configurationRegistry");
        field.setAccessible(true);
        field.set(h.service, configs);
        var owner = h.register("mode", Set.of());
        service.stateless(owner);
        String key = "mode:delay";
        var storage = new ConfigStorage<Integer>() {
            int value = 7;
            public Integer read() { return value; }
            public boolean save(Integer next) { value = next; return true; }
        };
        configs.register(owner, new ConfigDefinition<>(key, LocalizedText.of("delay"), LocalizedText.of(""), 0,
                ConfigTypes.integers(0, 60), storage, ConfigTiming.NEXT_MATCH, "s"));
        configs.beginMatch(oldId);
        configs.update(owner, key, 15, -1);
        var data = service.capture(oldId, now);
        configs.endMatch(oldId);
        prepare(data);
        configs.beginMatch(newId);
        service.restore();
        var value = configs.find(key).orElseThrow();
        assertEquals(7, value.effectiveValue());
        assertEquals(15, value.nextMatchValue());
        assertEquals(15, storage.value);
        service.undo();
        assertEquals(15, configs.find(key).orElseThrow().effectiveValue());
    }

    @Test void providerRemovedDuringCountdownCannotResume() {
        var handle = register(new Provider("mode"));
        prepare(service.capture(oldId, now));
        service.restore();
        service.restored();
        handle.close();
        assertThrows(IllegalStateException.class, service::validateResume);
        assertTrue(h.events.stream().noneMatch(MatchRecoveredEvent.class::isInstance));
    }

    @Test void successfulAttemptFiresDistinctLifecycleAndReleasesProviders() {
        register(new Provider("mode"));
        var archive = service.capture(oldId, now);
        prepare(archive);
        service.restore();
        service.restored();
        service.validateResume();
        service.resumed();
        service.undo();
        assertEquals(List.of("validate mode", "restore mode"), calls);
        assertEquals(List.of(MatchRecoveryPreparingEvent.class, MatchRecoveryRestoredEvent.class, MatchRecoveredEvent.class),
                h.events.stream().map(Object::getClass).toList());
        prepare(archive);
    }
}
