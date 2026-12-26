package com.caxture.manhuntuniversal.api.tracking;
import java.util.*;
/** Exactly one target source for TARGET; no source for DEFAULT/DISABLED. Not persisted. @since 1.2 */
public record TrackingOverrideRequest(TrackingOverrideMode mode, Optional<String> targetId,
                                      Optional<UUID> playerId, Optional<PlayerTrackingSelector> selector, List<String> selectableTargets) {
    public TrackingOverrideRequest(TrackingOverrideMode mode, Optional<String> targetId, Optional<UUID> playerId,
                                   Optional<PlayerTrackingSelector> selector) {
        this(mode, targetId, playerId, selector, List.of());
    }
    /** Grants a temporary, isolated manual selection. The supplied order is the menu order. */
    public static TrackingOverrideRequest selectable(List<String> targets) {
        return new TrackingOverrideRequest(TrackingOverrideMode.SELECTABLE, Optional.empty(), Optional.empty(), Optional.empty(), targets);
    }
    /** Restore a previous task choice without changing the participant's normal menu selection. */
    public static TrackingOverrideRequest selectable(List<String> targets, String initialTarget) {
        return new TrackingOverrideRequest(TrackingOverrideMode.SELECTABLE, Optional.of(initialTarget),
                Optional.empty(), Optional.empty(), targets);
    }
    public TrackingOverrideRequest {
        Objects.requireNonNull(mode); Objects.requireNonNull(targetId); Objects.requireNonNull(playerId); Objects.requireNonNull(selector);
        selectableTargets = List.copyOf(selectableTargets);
        if ((mode == TrackingOverrideMode.SELECTABLE) != !selectableTargets.isEmpty()
                || selectableTargets.size() > 32 || selectableTargets.stream().anyMatch(String::isBlank)
                || new HashSet<>(selectableTargets).size() != selectableTargets.size())
            throw new IllegalArgumentException("Expected 1 to 32 distinct selectable targets only for SELECTABLE");
        int sources=(targetId.isPresent()?1:0)+(playerId.isPresent()?1:0)+(selector.isPresent()?1:0);
        if (mode == TrackingOverrideMode.SELECTABLE) {
            if (playerId.isPresent() || selector.isPresent() || targetId.isPresent() && !selectableTargets.contains(targetId.get()))
                throw new IllegalArgumentException("Initial selection must belong to the menu");
        } else if (sources!=(mode==TrackingOverrideMode.TARGET?1:0)) throw new IllegalArgumentException("Invalid override sources");
        if(targetId.filter(String::isBlank).isPresent())throw new IllegalArgumentException("Empty target ID");
    }
    public static TrackingOverrideRequest defaults(){return new TrackingOverrideRequest(TrackingOverrideMode.DEFAULT,Optional.empty(),Optional.empty(),Optional.empty());}
    public static TrackingOverrideRequest disabled(){return new TrackingOverrideRequest(TrackingOverrideMode.DISABLED,Optional.empty(),Optional.empty(),Optional.empty());}
    public static TrackingOverrideRequest target(String id){return new TrackingOverrideRequest(TrackingOverrideMode.TARGET,Optional.of(id),Optional.empty(),Optional.empty());}
    public static TrackingOverrideRequest player(UUID id){return new TrackingOverrideRequest(TrackingOverrideMode.TARGET,Optional.empty(),Optional.of(id),Optional.empty());}
    public static TrackingOverrideRequest players(PlayerTrackingSelector selector){return new TrackingOverrideRequest(TrackingOverrideMode.TARGET,Optional.empty(),Optional.empty(),Optional.of(selector));}
}
