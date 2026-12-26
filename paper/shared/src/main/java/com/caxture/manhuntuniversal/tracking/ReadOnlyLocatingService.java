package com.caxture.manhuntuniversal.tracking;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.locating.*;
import com.caxture.manhuntuniversal.api.tracking.*;
import com.caxture.manhuntuniversal.extension.OwnedRegistry;
import com.caxture.manhuntuniversal.extension.tracking.TrackingLocateCoordinator;
import com.caxture.manhuntuniversal.extension.tracking.TrackingRegistryService;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Separate subscribers, same native search engines and extension I/O permits as the compass. */
final class ReadOnlyLocatingService implements LocatingService {
    private final OwnedRegistry owned;
    private final Supplier<Optional<MatchSnapshot>> match;
    interface Backend {
        Optional<PositionHistory> history(UUID player);
        Optional<StructureBounds> knownBounds(UUID player);
        boolean supports(LocationQuery query);
        void queryNative(UUID subscriber, LocationQuery query, java.util.function.BiConsumer<Optional<PortalPoint>, Boolean> callback);
        Optional<LocateResult> queryResult(LocationQuery query, Optional<PortalPoint> point, boolean probed);
        void cancelQuery(UUID subscriber);
    }

    private final Backend tracking;
    private final TrackingRegistryService registry;
    private final TrackingLocateCoordinator coordinator;
    private final Map<UUID, Task> tasks = new LinkedHashMap<>();
    private final LongSupplier nanos;
    private long serial;

    ReadOnlyLocatingService(OwnedRegistry owned, Supplier<Optional<MatchSnapshot>> match,
                            Backend tracking, TrackingRegistryService registry,
                            TrackingLocateCoordinator coordinator, LongSupplier nanos) {
        this.nanos = nanos;
        this.owned = owned;
        this.match = match;
        this.tracking = tracking;
        this.registry = registry;
        this.coordinator = coordinator;
    }

    @Override public Optional<PositionHistory> history(UUID player) {
        owned.requireThread();
        return tracking.history(Objects.requireNonNull(player));
    }

    @Override public Optional<StructureBounds> trackingBounds(UUID player) {
        owned.requireThread();
        return tracking.knownBounds(Objects.requireNonNull(player));
    }

    @Override public ExtensionResult<LocationTask> locate(ExtensionRegistration owner, LocationQuery query) {
        return owned.execute(owner, () -> {
            if (query == null) return reject(OperationStatus.INVALID_ARGUMENT, "Missing query");
            var current = match.get().orElse(null);
            if (current == null) return reject(OperationStatus.NO_ACTIVE_MATCH, "No match");
            if (!current.id().equals(query.sessionId())) return reject(OperationStatus.STALE_SESSION, "Match changed");
            if (current.state() != MatchState.RUNNING) return reject(OperationStatus.INVALID_STATE, "Match not running");
            if (!tracking.supports(query))
                return reject(OperationStatus.INVALID_ARGUMENT, "Invalid world, target or radius");
            boolean custom = !query.targetId().equals(LocationQuery.NETHER_PORTAL)
                    && ExtendedTrackingController.nativeTarget(query.targetId()) == TrackingTargetId.NONE;
            var binding = custom ? registry.locator(query.targetId()).orElse(null) : null;
            if (custom && (binding == null || !(binding.locator() instanceof IndependentTrackingLocator)))
                return reject(OperationStatus.INVALID_ARGUMENT, "Target does not support standalone queries");
            if (tasks.size() >= 64) return reject(OperationStatus.BUSY, "Locate queue full");
            var task = new Task(query, binding);
            task.handle = owned.add(owner, task::cancel);
            tasks.put(task.id, task);
            return ExtensionResult.ok(task);
        });
    }

    private static ExtensionResult<LocationTask> reject(OperationStatus status, String detail) {
        return ExtensionResult.rejected(status, detail);
    }

    boolean current(LocateRequest request) {
        var task = tasks.get(request.playerId());
        return task != null && task.request == request && task.active() && registry.revision() == request.targetRevision();
    }

    boolean complete(TrackingLocateCoordinator.Completion completion) {
        var task = tasks.get(completion.request().playerId());
        if (task == null || task.request != completion.request()) return false;
        task.answer = completion.result();
        return true;
    }

    void invalidate(Predicate<LocationQuery> matches) {
        for (Task task : List.copyOf(tasks.values())) if (matches.test(task.query)) owned.retire(task.handle);
    }

    void tick() {
        if (tasks.isEmpty()) return;
        int running = 0;
        long now = nanos.getAsLong();
        var session = match.get().filter(m -> m.state() == MatchState.RUNNING).map(MatchSnapshot::id);
        for (Task task : List.copyOf(tasks.values())) {
            if (!task.active() || session.filter(task.query.sessionId()::equals).isEmpty()
                    || task.binding != null && (task.binding.revision() != registry.revision()
                    || task.binding.owner().filter(owner -> !owned.valid(owner)).isPresent())) {
                owned.retire(task.handle);
                continue;
            }
            if (now - task.created >= 10_000_000_000L) task.answer = LocateResult.failed("Location query timed out");
            if (task.answer == null && task.point != null) {
                try {
                    task.answer = tracking.queryResult(task.query, task.point, task.probed).orElse(null);
                } catch (RuntimeException failure) {
                    task.failed(failure);
                }
                task.probed = true;
            }
            if (task.answer != null) task.publish();
            else if (task.started) running++;
        }
        // Admit at most one new native or provider subscription each tick.
        if (running < 8) {
            for (Task task : tasks.values()) if (!task.started) {
                try { task.start(); }
                catch (RuntimeException failure) { task.failed(failure); }
                break;
            }
        }
    }

    private final class Task implements LocationTask {
        final UUID id = UUID.randomUUID();
        final long created = nanos.getAsLong();
        final LocationQuery query;
        final TrackingRegistryService.LocatorBinding binding;
        final CompletableFuture<LocateResult> future = new CompletableFuture<>();
        ExtensionHandle handle;
        LocateRequest request;
        boolean started, probed;
        Optional<PortalPoint> point;
        LocateResult answer;

        Task(LocationQuery query, TrackingRegistryService.LocatorBinding binding) {
            this.query = query;
            this.binding = binding;
        }

        void failed(RuntimeException failure) {
            answer = LocateResult.failed("Location query failed");
            owned.report(failure);
        }

        void start() {
            started = true;
            if (binding == null) {
                tracking.queryNative(id, query, (value, succeeded) -> {
                    if (succeeded) point = value;
                    else answer = LocateResult.failed("Native search failed");
                });
                return;
            }
            // The internal scheduling key is never passed to the independent provider as a player.
            var provider = (IndependentTrackingLocator) binding.locator();
            request = new LocateRequest(query.sessionId(), binding.revision(), ++serial, id,
                    query.targetId(), query.origin(), query.origin(), Optional.empty(), query.radiusBlocks());
            var independent = new TrackingRegistryService.LocatorBinding(
                    (ignored, token) -> provider.locateIndependent(query, token), provider,
                    binding.owner(), false, Optional.of(ignored -> "independent"), binding.revision());
            if (!coordinator.request(request, independent)) answer = LocateResult.failed("Provider unavailable");
        }

        void publish() {
            if (answer.status() == LocateResult.Status.USE_CORE)
                answer = LocateResult.failed("No native provider for extension target");
            if (binding != null && answer.distanceFrom(query.origin()).orElse(0) > query.radiusBlocks())
                answer = LocateResult.notFound("Outside query radius");
            tasks.remove(id);
            owned.retire(handle);
            owned.callback(() -> future.complete(answer));
        }

        void cancel() {
            if (started) {
                if (binding == null) tracking.cancelQuery(id);
                else coordinator.cancel(id);
            }
            if (tasks.remove(id) != null) future.cancel(false);
        }

        @Override public CompletionStage<LocateResult> result() { return future.minimalCompletionStage(); }
        @Override public boolean active() { return handle.active(); }
        @Override public void close() { handle.close(); }
    }
}
