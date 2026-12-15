package com.haligali.messenger.util;

import com.haligali.messenger.XmppManager;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CarbonAndKeyTest {
    @Test public void ownLiveCarbonCopyDiscarded() {
        assertTrue(XmppManager.isOwnCarbonCopy(true, false));
        assertFalse(XmppManager.isOwnCarbonCopy(true, true));
        assertFalse(XmppManager.isOwnCarbonCopy(false, false));
    }

    @Test public void clearControlRequiresNumericTimestamp() {
        assertTrue(XmppManager.isClearControlBody("HGCLEAR1:1797178387126"));
        assertFalse(XmppManager.isClearControlBody("HGCLEAR1:"));
        assertFalse(XmppManager.isClearControlBody("HGCLEAR1:12a"));
        assertFalse(XmppManager.isClearControlBody("HGCLEAR1:0"));
        assertFalse(XmppManager.isClearControlBody("HGCLEAR1:1797178387126 hello"));
        assertFalse(XmppManager.isClearControlBody("привет"));
        assertFalse(XmppManager.isClearControlBody(null));
    }

    @Test public void knownKeyDoesNotReply() {
        assertFalse(XmppManager.shouldReplyToKey("KEY123", "KEY123"));
    }

    @Test public void unknownOrChangedKeyReplies() {
        assertTrue(XmppManager.shouldReplyToKey(null, "KEY123"));
        assertTrue(XmppManager.shouldReplyToKey("KEY123", "KEY456"));
    }

    @Test public void emptyNewKeyDoesNotReply() {
        assertFalse(XmppManager.shouldReplyToKey("KEY123", ""));
        assertFalse(XmppManager.shouldReplyToKey("KEY123", null));
    }
}
