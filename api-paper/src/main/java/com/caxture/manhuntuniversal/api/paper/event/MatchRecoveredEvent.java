package com.caxture.manhuntuniversal.api.paper.event;

import com.caxture.manhuntuniversal.api.recovery.RecoveryContext;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;

/** The recovered session has resumed. Schedule public API writes for the next tick. */
public final class MatchRecoveredEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final RecoveryContext context;

    public MatchRecoveredEvent(RecoveryContext context) {
        this.context = Objects.requireNonNull(context);
    }

    public RecoveryContext getContext() { return context; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
