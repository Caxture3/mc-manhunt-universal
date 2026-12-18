package com.caxture.manhuntuniversal.fabric.recovery;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryCameraTest {
    @Test
    void renewalTimeoutAndDisconnect() {
        long second = 1_000_000_000L;
        RecoveryCamera.update(true, 0);
        assertTrue(RecoveryCamera.locked(4 * second));
        RecoveryCamera.update(true, 4 * second);
        assertTrue(RecoveryCamera.locked(8 * second));
        assertFalse(RecoveryCamera.locked(9 * second));
        RecoveryCamera.update(true, 10 * second);
        RecoveryCamera.update(false, 10 * second);
        assertFalse(RecoveryCamera.locked(10 * second));
    }
}
