package example.mhu;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.paper.PaperManhuntUniversalApi;
import com.caxture.manhuntuniversal.api.paper.event.*;
import com.caxture.manhuntuniversal.api.recovery.*;
import com.caxture.manhuntuniversal.api.tracking.TrackingOverrideRequest;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;

import java.nio.ByteBuffer;
import java.util.*;

/**
 * Optional mode with one five-minute role timer and one village-tracking task.
 * Construct once on enable with a ROLES + TRACKING owner. No changes to core scheduling.
 */
public final class RecoveryExample implements RecoveryProvider, Listener {
    private static final int PERIOD = 5 * 60 * 20;
    private final PaperManhuntUniversalApi api;
    private final ExtensionRegistration owner;
    private final TrackingControlExample tracking;
    private record State(UUID session, int ticksLeft, Optional<UUID> viewer, boolean paused) {}
    private State state, before;
    private ExtensionHandle task;

    public RecoveryExample(Plugin plugin, PaperManhuntUniversalApi api, ExtensionRegistration owner) {
        this.api = api;
        this.owner = owner;
        this.tracking = new TrackingControlExample(api, owner);
        if (!api.capabilities().containsAll(Set.of(Capability.RECOVERY, Capability.ROLE_CONTROL, Capability.FORCED_TRACKING))
                || !owner.controls().containsAll(Set.of(ControlDomain.ROLES, ControlDomain.TRACKING))) {
            throw new IllegalStateException("Role and tracking control with recovery required");
        }
        var result = api.recovery().register(owner, 1, this);
        if (!result.successful()) throw new IllegalStateException(result.message());
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    @EventHandler public void started(MatchStartedEvent event) {
        var match = event.getMatch();
        var viewer = match.participants().values().stream().filter(p -> p.role() == TeamRole.HUNTER)
                .map(ParticipantSnapshot::id).sorted().findFirst();
        state = new State(match.id(), PERIOD, viewer, false);
        task = null;
    }

    @EventHandler public void ended(MatchEndedEvent event) {
        if (state != null && state.session.equals(event.getMatch().id())) {
            state = null;
            task = null;
        }
    }

    @Override public RecoverySnapshot capture(RecoveryContext context) {
        if (state == null || !state.session.equals(context.oldSessionId())) throw new IllegalStateException("Unknown session");
        // Retired handles (e.g. after elimination) must not recreate a completed task.
        var viewer = task != null && !task.active() ? Optional.<UUID>empty() : state.viewer;
        var out = ByteBuffer.allocate(viewer.isPresent() ? 20 : 4).putInt(state.ticksLeft);
        viewer.ifPresent(id -> out.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()));
        return new RecoverySnapshot(owner.id(), 1, out.array());
    }

    private State decode(RecoveryContext context, RecoverySnapshot snapshot) {
        var in = ByteBuffer.wrap(snapshot.bytes());
        if (in.remaining() != 4 && in.remaining() != 20) throw new IllegalArgumentException("Bad task length");
        int ticks = in.getInt();
        if (ticks < 1 || ticks > PERIOD) throw new IllegalArgumentException("Bad rotation timer");
        var viewer = in.hasRemaining() ? Optional.of(new UUID(in.getLong(), in.getLong())) : Optional.<UUID>empty();
        return new State(context.newSessionId(), ticks, viewer, true);
    }

    @Override public void validate(RecoveryContext context, RecoverySnapshot snapshot) { decode(context, snapshot); }

    @Override public void restore(RecoveryContext context, RecoverySnapshot snapshot) {
        before = state;
        state = decode(context, snapshot);
    }

    @Override public void undo(RecoveryContext context, RecoverySnapshot snapshot) {
        state = before;
        before = null;
    }

    @EventHandler public void recovered(MatchRecoveredEvent event) {
        if (state == null || !state.session.equals(event.getContext().newSessionId())) return;
        before = null;
        task = null;
        state = new State(state.session, state.ticksLeft, state.viewer, false);
    }

    private void tick() {
        if (!owner.active() || state == null || state.paused) return;
        var match = api.matches().current().orElse(null);
        if (match == null || !match.id().equals(state.session) || match.state() != MatchState.RUNNING) return;
        if (task == null && state.viewer.isPresent()) {
            UUID viewer = state.viewer.orElseThrow();
            var player = match.participants().get(viewer);
            if (player != null && !player.eliminated()) {
                // Build a fresh mutation for the new session, never reuse the old control revision.
                var result = tracking.commitCaptured(tracking.capture(viewer), TrackingOverrideRequest.target("core:village"));
                if (result.successful()) task = result.value().orElseThrow();
            }
        }
        int remaining = state.ticksLeft - 1;
        if (remaining == 0) {
            int runners = (int) match.participants().values().stream()
                    .filter(player -> !player.eliminated() && player.role() == TeamRole.RUNNER).count();
            var mutation = new MutationContext(owner, match.id(), match.revision(), "scheduled rotation");
            var result = api.roles().reroll(mutation, runners);
            if (state == null || !state.session.equals(match.id())) return;
            remaining = result.successful() ? PERIOD : 20;
        }
        state = new State(state.session, remaining, state.viewer, false);
    }
}
