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

    @Test public void directSendNeedsAtLeastOnePeerDevice() {
        // Intended devices exist only for our own other devices: never send OMEMO.
        assertFalse(OmemoSupport.canUseDirectEncryptedMessage(3, 0, false, false));
        // One usable peer device among stale skipped ones is enough.
        assertTrue(OmemoSupport.canUseDirectEncryptedMessage(3, 2, false, true));
        // Untrusted/changed peer identity still fails closed.
        assertFalse(OmemoSupport.canUseDirectEncryptedMessage(3, 1, true, true));
    }
}
