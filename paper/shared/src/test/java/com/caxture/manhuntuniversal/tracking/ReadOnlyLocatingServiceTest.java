package com.caxture.manhuntuniversal.tracking;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.locating.*;
import com.caxture.manhuntuniversal.api.tracking.*;
import com.caxture.manhuntuniversal.extension.OwnedRegistry;
import com.caxture.manhuntuniversal.extension.tracking.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import static org.junit.jupiter.api.Assertions.*;

class ReadOnlyLocatingServiceTest implements ReadOnlyLocatingService.Backend {
    private final UUID session = UUID.randomUUID();
    private final WorldPosition pos = new WorldPosition(UUID.randomUUID(), 5, 64, -5);
    private final LocationQuery portal = new LocationQuery(session, pos, LocationQuery.NETHER_PORTAL, 512);
    private final ExtensionRegistration owner = new ExtensionRegistration() {
        public String id() { return "test:queries"; }
        public Set<ControlDomain> controls() { return Set.of(); }
        public boolean active() { return true; }
        public void close() {}
    };
    private final OwnedRegistry owned = new OwnedRegistry(() -> {}, () -> null, value -> value == owner, error -> fail(error));
    private final TrackingRegistryService registry = new TrackingRegistryService(owned, new TrackingRegistryService.Runtime() {
        public Optional<TrackingViewerContext> viewer(UUID player) { throw new AssertionError(); }
        public boolean maySelect(UUID id) { throw new AssertionError(); }
        public Optional<String> selection(UUID id) { throw new AssertionError(); }
        public void selection(UUID id,String target) { throw new AssertionError(); }
        public Optional<TrackingSnapshot> snapshot(UUID id) { throw new AssertionError(); }
        public void refresh(UUID id) { throw new AssertionError(); }
        public void invalidate(TrackingInvalidation scope) {}
        public void catalogChanged() {}
    });
    private final Map<UUID, BiConsumer<Optional<PortalPoint>,Boolean>> work = new LinkedHashMap<>();
    private final TrackingLocateCoordinator coordinator = new TrackingLocateCoordinator(owned, System::nanoTime,
            this::current, this::completed);
    private long now;
    private final ReadOnlyLocatingService service = new ReadOnlyLocatingService(owned, () -> Optional.of(new MatchSnapshot(
            session, 1, MatchState.RUNNING, Instant.EPOCH, Optional.of(Instant.EPOCH), Map.of(), Optional.empty())),
            this, registry, coordinator, () -> now);

    private boolean current(LocateRequest request) { return service.current(request); }
    private void completed(TrackingLocateCoordinator.Completion event) { assertTrue(service.complete(event)); }
    public Optional<PositionHistory> history(UUID id) { return Optional.empty(); }
    public Optional<StructureBounds> knownBounds(UUID id) { return Optional.empty(); }
    public boolean supports(LocationQuery q) { return q.origin().worldId().equals(pos.worldId()); }
    public void queryNative(UUID id, LocationQuery q, BiConsumer<Optional<PortalPoint>,Boolean> callback) { work.put(id, callback); }
    public void cancelQuery(UUID id) { work.remove(id); }
    public Optional<LocateResult> queryResult(LocationQuery q, Optional<PortalPoint> p, boolean probed) {
        return Optional.of(LocateResult.found(pos, q.targetId()));
    }

    @Test void separateSubscriptionsAndSessionGatesDoNotTouchCompass() {
        assertEquals(OperationStatus.STALE_SESSION, service.locate(owner,
                new LocationQuery(UUID.randomUUID(),pos,portal.targetId(),512)).status());
        var first = service.locate(owner,portal).value().orElseThrow();
        var second = service.locate(owner,portal).value().orElseThrow();
        service.tick();
        service.tick();
        assertEquals(2, work.size());
        first.close();
        assertFalse(first.active());
        assertEquals(1, work.size());
        work.values().iterator().next().accept(Optional.of(new PortalPoint(5,64,-5)), true);
        service.tick();
        assertEquals(pos, second.result().toCompletableFuture().join().position().orElseThrow());
        assertFalse(second.active());
        assertTrue(work.isEmpty());
        var last = service.locate(owner,portal).value().orElseThrow();
        owned.closeOwner(owner);
        assertTrue(last.result().toCompletableFuture().isCompletedExceptionally());
    }

    @Test void timeoutAndInvalidationRejectLateNativeCallbacks() {
        var first = service.locate(owner, portal).value().orElseThrow();
        service.tick();
        var stale = work.values().iterator().next();
        now = TimeUnit.SECONDS.toNanos(10);
        service.tick();
        assertTrue(work.isEmpty());
        stale.accept(Optional.empty(), true);
        var second = service.locate(owner, portal).value().orElseThrow();
        service.tick();
        var staleAgain = work.values().iterator().next();
        service.invalidate(q -> q.equals(portal));
        staleAgain.accept(Optional.empty(), true);
        service.tick();
        assertTrue(work.isEmpty());
        assertEquals(LocateResult.Status.FAILED, first.result().toCompletableFuture().join().status());
        assertTrue(second.result().toCompletableFuture().isCompletedExceptionally());
    }

    @Test void independentProvidersShareWorkAndReturnWorldCheckedBounds() {
        var future = new CompletableFuture<LocateResult>();
        int[] calls = {0};
        var provider = new IndependentTrackingLocator() {
            public CompletionStage<LocateResult> locateIndependent(LocationQuery query, CancellationToken token) {
                calls[0]++;
                return future;
            }
            public CompletionStage<LocateResult> locate(LocateRequest request, CancellationToken token) {
                throw new AssertionError("Compass provider invoked");
            }
        };
        registry.register(owner,new TrackingTargetDefinition("test:site", LocalizedText.of("Site"), TrackingWorld.current(), provider));
        var query = new LocationQuery(session,pos,"test:site",512);
        var first = service.locate(owner,query).value().orElseThrow();
        var second = service.locate(owner,query).value().orElseThrow();
        service.tick(); service.tick(); coordinator.tick();
        assertEquals(1, calls[0]);
        first.close();
        assertEquals(1, coordinator.inFlight());
        var bounds = new StructureBounds(pos.worldId(),0,0,-10,12,80,1);
        future.complete(LocateResult.found(pos,"test",bounds));
        coordinator.tick(); service.tick();
        var result = second.result().toCompletableFuture().join();
        assertEquals(bounds, result.bounds().orElseThrow());
        assertEquals(0, result.distanceFrom(pos).orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> LocateResult.found(
                new WorldPosition(UUID.randomUUID(),0,0,0), "test", bounds));
    }
}
