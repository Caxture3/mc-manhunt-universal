package com.caxture.manhuntuniversal.extension;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.paper.event.*;
import com.caxture.manhuntuniversal.api.recovery.*;
import com.caxture.manhuntuniversal.api.recovery.RecoveryContext.Stage;
import com.caxture.manhuntuniversal.extension.config.ConfigurationRegistryService;
import org.bukkit.event.Event;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Main-thread bridge between the core recovery transaction and extension registrations. */
public final class RecoveryService implements RecoveryRegistry {
    private final OwnedRegistry owned;
    private final ExtensionRegistry owners;
    private final Supplier<ConfigurationRegistryService> configuration;
    private final Consumer<Event> fire;
    private final Map<ExtensionRegistration, Binding> declarations = new IdentityHashMap<>();
    private RecoveryStatus status = new RecoveryStatus("DISABLED", "", Optional.empty(), 0, 0);
    private Attempt attempt;

    private record Binding(ExtensionRegistration owner, RecoveryArchive.Dependency dependency, RecoveryProvider provider) {}

    private static final class Attempt {
        final UUID oldId, newId;
        final Instant savedAt;
        final int seconds;
        final Deque<Binding> applied = new ArrayDeque<>();
        List<Binding> bindings;
        RecoveryArchive archive;
        Map<String, Object> previousFrozen;
        Stage stage;

        Attempt(UUID oldId, UUID newId, Instant savedAt, int seconds) {
            this.oldId = oldId;
            this.newId = newId;
            this.savedAt = savedAt;
            this.seconds = seconds;
        }

        RecoveryContext context(Stage next) {
            return new RecoveryContext(oldId, newId, savedAt, next, seconds);
        }
    }

    RecoveryService(OwnedRegistry owned, ExtensionRegistry owners, Supplier<ConfigurationRegistryService> configuration,
                    Consumer<Event> fire) {
        this.owned = owned;
        this.owners = owners;
        this.configuration = configuration;
        this.fire = fire;
    }

    @Override public ExtensionResult<ExtensionHandle> register(ExtensionRegistration owner, int version,
                                                               RecoveryProvider provider) {
        return owned.execute(owner, () -> version <= 0 || provider == null
                ? ExtensionResult.rejected(OperationStatus.INVALID_ARGUMENT, "Positive version and provider required")
                : declare(owner, version, provider));
    }

    @Override public ExtensionResult<ExtensionHandle> stateless(ExtensionRegistration owner) {
        return owned.execute(owner, () -> declare(owner, 0, null));
    }

    private ExtensionResult<ExtensionHandle> declare(ExtensionRegistration owner, int version, RecoveryProvider provider) {
        if (declarations.containsKey(owner)) {
            return ExtensionResult.rejected(OperationStatus.CONTROL_CONFLICT, "Recovery already declared");
        }
        String controls = String.join(",", owner.controls().stream().map(Enum::name).sorted().toList());
        var dependency = new RecoveryArchive.Dependency(owner.id(), owners.pluginName(owner), controls, version);
        declarations.put(owner, new Binding(owner, dependency, provider));
        return ExtensionResult.ok(owned.add(owner, () -> declarations.remove(owner)));
    }

    @Override public RecoveryStatus status() { owned.requireThread(); return status; }

    public void statusUpdate(String phase, String detail, Instant latest, long bytes, long skips) {
        owned.requireThread();
        status = new RecoveryStatus(phase, Objects.requireNonNullElse(detail, ""), Optional.ofNullable(latest), bytes, skips);
    }

    private List<Binding> bindings() {
        return owners.activeOwners().stream().map(owner -> {
            Binding binding = declarations.get(owner);
            if (binding == null) throw new IllegalStateException("Missing recovery declaration: " + owner.id());
            return binding;
        }).toList();
    }

    private void checkBindings(List<Binding> expected) {
        List<Binding> current = bindings();
        if (current.size() != expected.size()) throw new IllegalStateException("Recovery owners changed");
        for (int i = 0; i < expected.size(); i++) {
            if (current.get(i) != expected.get(i)) throw new IllegalStateException("Recovery registration changed");
        }
    }

    private static List<RecoveryArchive.Dependency> dependencies(List<Binding> bindings) {
        return bindings.stream().map(Binding::dependency).toList();
    }

    public Map<String, byte[]> capture(UUID session, Instant savedAt) {
        return guarded(() -> {
            var context = new RecoveryContext(session, session, savedAt, Stage.CAPTURE, 0);
            var bindings = bindings();
            Map<String, RecoverySnapshot> snapshots = new HashMap<>();
            long total = 0;
            for (Binding binding : bindings) {
                if (binding.provider == null) continue;
                requireActive(binding);
                var snapshot = Objects.requireNonNull(binding.provider.capture(context));
                if (!snapshot.id().equals(binding.owner.id()) || snapshot.version() != binding.dependency.version()) {
                    throw new IllegalStateException("Incompatible recovery snapshot: " + binding.owner.id());
                }
                total += snapshot.size();
                if (total > RecoveryArchive.MAX_BYTES) throw new IllegalStateException("Extension payloads exceed 8 MiB");
                snapshots.put(snapshot.id(), snapshot);
            }
            checkBindings(bindings);
            var configs = configuration.get();
            var archive = new RecoveryArchive(snapshots, configs == null ? Map.of() : configs.frozenExtensions(session));
            return archive.encode(session, dependencies(bindings));
        });
    }

    public void prepare(UUID oldId, UUID newId, Instant savedAt, Map<String, byte[]> data, int seconds) {
        guarded(() -> {
            if (attempt != null) throw new IllegalStateException("Recovery already pending");
            if (oldId.equals(newId)) throw new IllegalArgumentException("Recovery requires a new session");
            Attempt tx = attempt = new Attempt(oldId, newId, savedAt, seconds);
            var context = tx.context(Stage.VALIDATE);
            tx.bindings = bindings();
            tx.archive = RecoveryArchive.decode(oldId, dependencies(tx.bindings), data);
            var configs = configuration.get();
            if (configs != null) configs.validateFrozenExtensions(tx.archive.frozen());
            else if (!tx.archive.frozen().isEmpty()) throw new IllegalStateException("Configuration registry unavailable");
            for (Binding binding : tx.bindings) {
                if (binding.provider == null) continue;
                requireActive(binding);
                binding.provider.validate(context, tx.archive.snapshots().get(binding.owner.id()));
            }
            checkBindings(tx.bindings);
            var event = new MatchRecoveryPreparingEvent(tx.context(Stage.PREPARING));
            fire.accept(event);
            if (event.isCancelled()) throw new IllegalStateException("Recovery cancelled");
            checkBindings(tx.bindings);
            tx.stage = Stage.PREPARING;
            return null;
        });
    }

    public void restore() {
        guarded(() -> {
            Attempt tx = requireAttempt(Stage.PREPARING);
            tx.stage = null;
            var context = tx.context(Stage.RESTORE);
            var configs = configuration.get();
            if (configs != null) {
                tx.previousFrozen = configs.frozenExtensions(tx.newId);
                configs.restoreFrozenExtensions(tx.newId, tx.archive.frozen());
            }
            for (Binding binding : tx.bindings) {
                if (binding.provider == null) continue;
                requireActive(binding);
                // Even a provider that throws part way through restore may have changed state.
                tx.applied.push(binding);
                binding.provider.restore(context, tx.archive.snapshots().get(binding.owner.id()));
            }
            checkBindings(tx.bindings);
            tx.stage = Stage.RESTORE;
            return null;
        });
    }

    public void restored() {
        guarded(() -> {
            Attempt tx = requireAttempt(Stage.RESTORE);
            fire.accept(new MatchRecoveryRestoredEvent(tx.context(Stage.RESTORED)));
            checkBindings(tx.bindings);
            tx.stage = Stage.RESTORED;
            return null;
        });
    }

    public void validateResume() {
        guarded(() -> {
            checkBindings(requireAttempt(Stage.RESTORED).bindings);
            return null;
        });
    }

    public void resumed() {
        guarded(() -> {
            Attempt tx = requireAttempt(Stage.RESTORED);
            fire.accept(new MatchRecoveredEvent(tx.context(Stage.RESUMED)));
            attempt = null;
            return null;
        });
    }

    public void undo() {
        guarded(() -> {
            Attempt tx = attempt;
            if (tx == null || tx.stage == Stage.UNDO) return null;
            tx.stage = Stage.UNDO;
            var context = tx.context(Stage.UNDO);
            var failure = new IllegalStateException("Extension rollback incomplete");
            while (!tx.applied.isEmpty()) {
                Binding binding = tx.applied.pop();
                try {
                    requireActive(binding);
                    binding.provider.undo(context, tx.archive.snapshots().get(binding.owner.id()));
                } catch (Exception | LinkageError | AssertionError error) {
                    failure.addSuppressed(error);
                }
            }
            if (tx.previousFrozen != null) {
                try { configuration.get().restoreFrozenExtensions(tx.newId, tx.previousFrozen); }
                catch (RuntimeException | LinkageError | AssertionError error) { failure.addSuppressed(error); }
            }
            if (failure.getSuppressed().length != 0) throw failure;
            return null;
        });
    }

    public void failed(String reason, boolean rolledBack) {
        guarded(() -> {
            var context = Optional.ofNullable(attempt).map(tx -> tx.context(Stage.FAILED));
            attempt = null;
            fire.accept(new MatchRecoveryFailedEvent(context, reason, rolledBack));
            return null;
        });
    }

    private void requireActive(Binding binding) {
        if (!owned.valid(binding.owner) || declarations.get(binding.owner) != binding) {
            throw new IllegalStateException("Recovery provider detached: " + binding.owner.id());
        }
    }

    private Attempt requireAttempt(Stage expected) {
        if (attempt == null || attempt.stage != expected) throw new IllegalStateException("Unexpected recovery stage");
        checkBindings(attempt.bindings);
        return attempt;
    }

    @FunctionalInterface private interface Action<T> { T run() throws Exception; }

    private <T> T guarded(Action<T> action) {
        owned.requireThread();
        if (owned.busy()) throw new IllegalStateException("Nested recovery operation");
        return owned.invoke(() -> {
            try { return action.run(); }
            catch (RuntimeException error) { throw error; }
            catch (Exception | LinkageError | AssertionError error) {
                throw new IllegalStateException("Recovery failed: " + error.getMessage(), error);
            }
        });
    }
}
