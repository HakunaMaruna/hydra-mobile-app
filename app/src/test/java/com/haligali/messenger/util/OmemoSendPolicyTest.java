package com.haligali.messenger.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Policy tests for OMEMO skipped-device handling. */
public class OmemoSendPolicyTest {
    @Test public void oneStaleSkippedDeviceDoesNotBlockSend() {
        assertTrue(OmemoSupport.canUseEncryptedMessage(2, 1, false));
    }

    @Test public void allDevicesSkippedBlocksSend() {
        assertFalse(OmemoSupport.canUseEncryptedMessage(2, 2, false));
    }

    @Test public void noIntendedDevicesBlocksSend() {
        assertFalse(OmemoSupport.canUseEncryptedMessage(0, 0, false));
    }

    @Test public void untrustedChangedIdentityStillFailsClosed() {
        assertFalse(OmemoSupport.canUseEncryptedMessage(2, 1, true));
    }
}
