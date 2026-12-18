package com.caxture.manhuntuniversal.api.paper.event;

import com.caxture.manhuntuniversal.api.recovery.RecoveryContext;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;

/** After validation and before changing live state. Cancellation rejects recovery. */
public final class MatchRecoveryPreparingEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final RecoveryContext context;
    private boolean cancelled;

    public MatchRecoveryPreparingEvent(RecoveryContext context) {
        this.context = Objects.requireNonNull(context);
    }

    public RecoveryContext getContext() { return context; }
    public int getCountdownSeconds() { return context.countdownSeconds(); }
    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean cancelled) { this.cancelled = cancelled; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
