package com.caxture.manhuntuniversal.api.recovery;

import com.caxture.manhuntuniversal.api.ExtensionHandle;
import com.caxture.manhuntuniversal.api.ExtensionRegistration;
import com.caxture.manhuntuniversal.api.ExtensionResult;

/** Main-thread declarations for match recovery. Exactly one declaration is needed per active registration. */
public interface RecoveryRegistry {
    /** Register a provider under the owner's stable ID and positive snapshot schema version. */
    ExtensionResult<ExtensionHandle> register(ExtensionRegistration owner, int version, RecoveryProvider provider);

    /** Declare that the extension requires no per-match state beyond frozen configuration. */
    ExtensionResult<ExtensionHandle> stateless(ExtensionRegistration owner);

    /** Current operational status, independent of the RECOVERY capability. */
    RecoveryStatus status();
}
