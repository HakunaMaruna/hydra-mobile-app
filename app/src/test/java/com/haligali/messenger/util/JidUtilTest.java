package com.haligali.messenger.util;

import com.haligali.messenger.XmppManager;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JidUtilTest {
    @Test public void normalizeAddsDomain() {
        assertEquals("alice@localhost", XmppManager.normalizeJidStatic("  Alice  ", "localhost"));
    }

    @Test public void normalizeLowercasesAndStripsResource() {
        assertEquals("bob@localhost", XmppManager.normalizeJidStatic("Bob@LOCALHOST/res", "localhost"));
    }

    @Test public void normalizeForcesOwnDomainForIp() {
        // User typed the server IP as the domain: must collapse to our own domain,
        // otherwise the peer becomes bob@194.226.187.109 (a foreign server) and
        // messages bounce with host-unknown.
        assertEquals("bob@localhost", XmppManager.normalizeJidStatic("bob@194.226.187.109", "localhost"));
    }

    @Test public void normalizeForcesOwnDomainForWebDomain() {
        assertEquals("bob@localhost", XmppManager.normalizeJidStatic("Bob@hydrachat.online/res", "localhost"));
    }

    @Test public void normalizeKeepsConferenceDomain() {
        assertEquals("room@conference.localhost", XmppManager.normalizeJidStatic("room@conference.localhost", "localhost"));
    }

    @Test public void normalizeForcesConferenceOwnDomainForIp() {
        // Typed room address with the server IP as conference domain must
        // collapse to conference.localhost, otherwise join targets a foreign
        // service and fails with host-unknown.
        assertEquals("room1@conference.localhost", XmppManager.normalizeJidStatic("room1@conference.example.com", "localhost"));
        assertEquals("room2@conference.localhost", XmppManager.normalizeJidStatic("room2@conference.example.com", "localhost"));
    }

    @Test public void conferenceDetected() {
        assertTrue(XmppManager.isConferenceJid("room@conference.localhost"));
        assertFalse(XmppManager.isConferenceJid("alice@localhost"));
    }
}
