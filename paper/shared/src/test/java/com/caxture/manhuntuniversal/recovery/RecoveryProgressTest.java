package com.caxture.manhuntuniversal.recovery;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import static com.caxture.manhuntuniversal.recovery.RecoveryProgress.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class RecoveryProgressTest {
    @Test void distinguishesEarlyEndFailureAndExpiredSnapshots() {
        Instant end = Instant.EPOCH;
        assertEquals(AGENT_PENDING,atEnd("preparing",ATTACHING,null,end,true));
        assertEquals(INCOMPLETE,atEnd("preparing",BUILDING,null,end,true));
        assertEquals(NO_FIRST,atEnd("preparing",FIRST,null,end,true));
        assertEquals(DISABLED,atEnd("disabled","",null,end,false));
        assertEquals(EXPIRED,atEnd("recording","",end.minusSeconds(16),end,true));
        assertEquals(MISSING,atEnd("recording","",end.minusSeconds(15),end,true));
        assertEquals("disk full",atEnd("failed","disk full",null,end,true));
        assertEquals("missing agent",atEnd("unavailable","missing agent",null,end,true));
    }
}
