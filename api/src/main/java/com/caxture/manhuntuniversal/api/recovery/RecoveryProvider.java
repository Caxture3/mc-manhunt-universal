package com.caxture.manhuntuniversal.api.recovery;

/**
 * Synchronous main-thread callbacks. Capture and validate must be read-only.
 * Throw an exception to reject a snapshot or abort restoration. Public API writes
 * are guarded during callbacks. Schedule new writes after MatchRecoveredEvent.
 */
public interface RecoveryProvider {
    /** Copy only match-local data, using the registration ID and declared schema version. */
    RecoverySnapshot capture(RecoveryContext context) throws Exception;

    /** Check the full snapshot without changing live state. */
    void validate(RecoveryContext context, RecoverySnapshot snapshot) throws Exception;

    /** Apply to the new session. Save enough state to undo a partially completed application. */
    void restore(RecoveryContext context, RecoverySnapshot snapshot) throws Exception;

    /** Reverse this attempt, including changes made before restore threw. Called in reverse provider order. */
    void undo(RecoveryContext context, RecoverySnapshot snapshot) throws Exception;
}
