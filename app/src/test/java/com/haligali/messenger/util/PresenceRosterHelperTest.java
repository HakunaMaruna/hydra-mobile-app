package com.haligali.messenger.util;

import org.junit.Test;
import static org.junit.Assert.*;

/**
 * JVM contract tests for PresenceRosterHelper (P2-X6).
 * Locks status-mapping behavior to match XmppManager.presenceListener.
 */
public class PresenceRosterHelperTest {

    @Test
    public void unavailable_mapsToOffline() {
        assertEquals("offline", PresenceRosterHelper.statusForPresence("unavailable", null));
        assertEquals("offline", PresenceRosterHelper.statusForPresence("UNAVAILABLE", "away")); // mode ignored for unavailable
    }

    @Test
    public void available_withoutAwayMode_mapsToOnline() {
        assertEquals("online", PresenceRosterHelper.statusForPresence("available", null));
        assertEquals("online", PresenceRosterHelper.statusForPresence("available", "chat"));
        assertEquals("online", PresenceRosterHelper.statusForPresence("AVAILABLE", "Chat"));
        assertEquals("online", PresenceRosterHelper.statusForPresence("available", "unknown"));
    }

    @Test
    public void available_withAwayModes_mapsToAway() {
        assertEquals("away", PresenceRosterHelper.statusForPresence("available", "away"));
        assertEquals("away", PresenceRosterHelper.statusForPresence("available", "xa"));
        assertEquals("away", PresenceRosterHelper.statusForPresence("available", "dnd"));
        assertEquals("away", PresenceRosterHelper.statusForPresence("available", "DND"));
    }

    @Test
    public void nonStatusTypes_returnNull_noStatusChange() {
        // XmppManager handles these separately (friendship flow) or ignores them.
        assertNull(PresenceRosterHelper.statusForPresence("subscribe", null));
        assertNull(PresenceRosterHelper.statusForPresence("subscribed", null));
        assertNull(PresenceRosterHelper.statusForPresence("unsubscribed", null));
        assertNull(PresenceRosterHelper.statusForPresence("unsubscribe", null));
        assertNull(PresenceRosterHelper.statusForPresence("error", null));
        assertNull(PresenceRosterHelper.statusForPresence("probe", null));
        assertNull(PresenceRosterHelper.statusForPresence(null, null));
        assertNull(PresenceRosterHelper.statusForPresence("", null));
        assertNull(PresenceRosterHelper.statusForPresence("  ", "away"));
    }

    @Test
    public void isAwayMode_onlyAwayXaDnd() {
        assertTrue(PresenceRosterHelper.isAwayMode("away"));
        assertTrue(PresenceRosterHelper.isAwayMode("xa"));
        assertTrue(PresenceRosterHelper.isAwayMode("dnd"));
        assertTrue(PresenceRosterHelper.isAwayMode(" DND "));

        assertFalse(PresenceRosterHelper.isAwayMode(null));
        assertFalse(PresenceRosterHelper.isAwayMode(""));
        assertFalse(PresenceRosterHelper.isAwayMode("chat"));
        assertFalse(PresenceRosterHelper.isAwayMode("online"));
    }

    @Test
    public void constants_matchChatStoreContract() {
        // Guard against accidental drift from ChatStore.STATUS_* string values.
        assertEquals("online", PresenceRosterHelper.STATUS_ONLINE);
        assertEquals("offline", PresenceRosterHelper.STATUS_OFFLINE);
        assertEquals("away", PresenceRosterHelper.STATUS_AWAY);
    }
}
