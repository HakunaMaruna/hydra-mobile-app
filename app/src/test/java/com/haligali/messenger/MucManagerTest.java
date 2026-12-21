package com.haligali.messenger;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Pure-JVM checks for MucManager JID/own-reflection rules (3.1.5). */
public class MucManagerTest {

    @Test public void conferenceJidDetectionIsCaseInsensitiveAndNullSafe() {
        assertFalse(MucManager.isConferenceJid(null));
        assertFalse(MucManager.isConferenceJid(""));
        assertTrue(MucManager.isConferenceJid("room@conference.localhost"));
        assertTrue(MucManager.isConferenceJid("ROOM@CONFERENCE.EXAMPLE"));
        assertFalse(MucManager.isConferenceJid("bob@localhost"));
    }

    @Test public void bareStripsResourceAndHandlesNull() {
        assertEquals("", MucManager.bare(null));
        assertEquals("room@conference.localhost", MucManager.bare("room@conference.localhost"));
        assertEquals("room@conference.localhost", MucManager.bare("room@conference.localhost/alice"));
        assertEquals("room@conference.localhost", MucManager.bare("room@conference.localhost/alice/phone"));
    }

    @Test public void ownSenderMatchesOccupantJidEvenWithDifferentResource() {
        assertTrue(MucManager.isOwnMucSender(
                "alice@localhost", "room@conference.localhost/other", "alice@localhost/phone",
                "alice", "other"));
    }

    @Test public void ownSenderMatchesNicknameWhenRoomHidesRealJid() {
        assertTrue(MucManager.isOwnMucSender(
                "alice@localhost", "room@conference.localhost/AliceNick", null,
                "alicenick", "AliceNick"));
    }

    @Test public void ownSenderFallsBackToBareJidComparison() {
        assertTrue(MucManager.isOwnMucSender(
                "alice@localhost", "ALICE@localhost/resource", null, null, null));
        assertFalse(MucManager.isOwnMucSender(
                "alice@localhost", "bob@localhost/resource", "bob@localhost/phone",
                "bob", "resource"));
    }

    @Test public void ownSenderRequiresOwnBareJid() {
        assertFalse(MucManager.isOwnMucSender(null, "room@conference.localhost/nick", "alice@localhost", "nick", "nick"));
        assertFalse(MucManager.isOwnMucSender("", "room@conference.localhost/nick", "alice@localhost", "nick", "nick"));
        assertFalse(MucManager.isOwnMucSender("alice@localhost", null, null, null, null));
    }
}
