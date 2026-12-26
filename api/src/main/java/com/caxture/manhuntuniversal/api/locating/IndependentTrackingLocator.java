package com.caxture.manhuntuniversal.api.locating;

import com.caxture.manhuntuniversal.api.tracking.*;
import java.util.concurrent.CompletionStage;

/** Optional extra contract on a registered tracking locator that also accepts player-free queries. */
public interface IndependentTrackingLocator extends TrackingLocator {
    CompletionStage<LocateResult> locateIndependent(LocationQuery query, CancellationToken cancellation);
}
