package com.caxture.manhuntuniversal.api;

import java.util.Set;

/**
 * Public extension service. Obtain this service from the platform's service registry.
 * All live queries and mutations require the server main thread. Snapshots are immutable.
 * Mutation failures are returned as statuses; reentrant mutation requests return BUSY.
 */
public interface ManhuntUniversalApi {
    /** Session-scoped read-only queries and participant history. @since 1.4 */
    default com.caxture.manhuntuniversal.api.locating.LocatingService locating() {
        throw new UnsupportedOperationException("Read-only locating unavailable");
    }

    /** Optional since 1.3. Check RECOVERY and the live status separately. */
    default com.caxture.manhuntuniversal.api.recovery.RecoveryRegistry recovery() {
        throw new UnsupportedOperationException("Recovery unavailable");
    }

    /** Optional API 1.1 capability; check capabilities before calling. */
    default com.caxture.manhuntuniversal.api.config.ConfigurationRegistry configuration() {
        throw new UnsupportedOperationException("Configuration registry unavailable");
    }
    /** Optional API 1.1 capability; check capabilities before calling. */
    default com.caxture.manhuntuniversal.api.feature.FeatureRegistry features() {
        throw new UnsupportedOperationException("Feature registry unavailable");
    }
    /** Optional API 1.1 capability; check capabilities before calling. */
    default com.caxture.manhuntuniversal.api.text.TextRegistry texts() {
        throw new UnsupportedOperationException("Text registry unavailable");
    }
    /** Optional API 1.1 capability; check capabilities before calling. */
    default com.caxture.manhuntuniversal.api.tracking.TrackingRegistry tracking() {
        throw new UnsupportedOperationException("Tracking registry unavailable");
    }
    /**
     * Independent semantic version of this extension API.
     * @return the requested value or operation outcome
     */
    String apiVersion();
    /**
     * Immutable supported capability set.
     * @return the requested value or operation outcome
     */
    Set<Capability> capabilities();
    /**
     * Access to detached match snapshots.
     * @return the requested value or operation outcome
     */
    MatchQuery matches();
    /**
     * Access to lifecycle control; requires MATCH ownership.
     * @return the requested value or operation outcome
     */
    MatchController control();
    /**
     * Access to atomic role changes; requires ROLES ownership.
     * @return the requested value or operation outcome
     */
    RoleController roles();
    /**
     * Access to elimination and revival; requires PARTICIPANTS ownership.
     * @return the requested value or operation outcome
     */
    ParticipantController participants();
}
