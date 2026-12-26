package example.mhu;

import com.caxture.manhuntuniversal.api.*;
import com.caxture.manhuntuniversal.api.locating.*;
import com.caxture.manhuntuniversal.api.tracking.*;
import java.util.*;

/** SDK 1.4. Use on the server thread, outside callbacks. */
public record TaskApiExample(ManhuntUniversalApi api, ExtensionRegistration owner) {
    /** Requires TRACKING. Close the returned handle when the task ends. */
    public ExtensionResult<ExtensionHandle> grantNetherMenu(UUID player) {
        var match = api.matches().current().orElseThrow();
        var control = api.tracking().control();
        var revision = control.snapshot(player).orElseThrow().revision();
        var context = new MutationContext(owner, match.id(), match.revision(), "nether-task");
        var mutation = new TrackingControlMutation(new TrackingMutation(context, player), revision);
        return control.apply(mutation, TrackingOverrideRequest.selectable(
                List.of("core:nether_fortress", "core:bastion_remnant")));
    }

    /** Requires VICTORY. Retain the context captured when the outcome was decided. */
    public OperationResult draw(MutationContext decision) {
        return api.control().finish(decision, new Victory(MatchWinner.DRAW, "猎人击杀了队友"));
    }

    /** Uses the last actual exit as origin, even if the participant has since moved. */
    public Optional<ExtensionResult<LocationTask>> nearestPortalAfterCrossing(UUID player, UUID fromWorld, int radius) {
        return api.locating().history(player).flatMap(history -> history.lastPassageFrom(fromWorld)
                .map(passage -> api.locating().locate(owner, new LocationQuery(
                        history.sessionId(), passage.exit(), LocationQuery.NETHER_PORTAL, radius))));
    }

    public Optional<WorldPosition> lastPosition(UUID player, UUID world) {
        return api.locating().history(player).flatMap(history -> history.lastIn(world));
    }

    public Optional<StructureBounds> currentStructure(UUID player) {
        return api.locating().trackingBounds(player);
    }
}
