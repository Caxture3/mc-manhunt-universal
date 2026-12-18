package com.caxture.manhuntuniversal.api.paper.event;

import com.caxture.manhuntuniversal.api.recovery.RecoveryContext;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;
import java.util.Optional;

/** Recovery was rejected or aborted. The context is absent if the snapshot could not be identified. */
public final class MatchRecoveryFailedEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Optional<RecoveryContext> context;
    private final String reason;
    private final boolean rolledBack;

    public MatchRecoveryFailedEvent(Optional<RecoveryContext> context, String reason, boolean rolledBack) {
        this.context = Objects.requireNonNull(context);
        this.reason = Objects.requireNonNull(reason);
        this.rolledBack = rolledBack;
    }

    public Optional<RecoveryContext> getContext() { return context; }
    public String getReason() { return reason; }
    public boolean isRolledBack() { return rolledBack; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
