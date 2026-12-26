package com.caxture.manhuntuniversal.api.locating;

import com.caxture.manhuntuniversal.api.*;
import java.util.*;

/** Main-thread read access. No compass, selection or TRACKING ownership required. */
public interface LocatingService {
    ExtensionResult<LocationTask> locate(ExtensionRegistration owner, LocationQuery query);
    Optional<PositionHistory> history(UUID participantId);
    Optional<StructureBounds> trackingBounds(UUID participantId);
}
