package com.caxture.manhuntuniversal.api.locating;

import com.caxture.manhuntuniversal.api.ExtensionHandle;
import com.caxture.manhuntuniversal.api.tracking.LocateResult;
import java.util.concurrent.CompletionStage;

/** Close on the server thread to cancel only this subscription. */
public interface LocationTask extends ExtensionHandle {
    CompletionStage<LocateResult> result();
}
