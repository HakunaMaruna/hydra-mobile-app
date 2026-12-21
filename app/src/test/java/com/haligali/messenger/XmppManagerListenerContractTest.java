package com.haligali.messenger;

import org.junit.Test;
import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Characterization contract for XmppManager / ConnectionManager listener wiring (P2-X2).
 *
 * <p>These tests lock the structural contract BEFORE refactoring (P2-X3/P2-X4):
 * listener field names/types, attach/detach methods, and room-event dispatch entry point.
 * They run on plain JVM (JUnit 4 only) and do not require Android context or a live server.</p>
 */
public class XmppManagerListenerContractTest {

    @Test
    public void xmppManager_hasMessagePresenceRoomEventsListenerFields() throws Exception {
        Field msg = XmppManager.class.getDeclaredField("messageListener");
        Field pres = XmppManager.class.getDeclaredField("presenceListener");
        Field room = XmppManager.class.getDeclaredField("roomEventsListener");

        assertEquals("org.jivesoftware.smack.StanzaListener", msg.getType().getName());
        assertEquals("org.jivesoftware.smack.StanzaListener", pres.getType().getName());
        assertEquals("org.jivesoftware.smack.StanzaListener", room.getType().getName());

        // package-private/final-ish fields exist as stable wiring points
        assertFalse(Modifier.isPrivate(msg.getModifiers()));
        assertFalse(Modifier.isPrivate(pres.getModifiers()));
        assertFalse(Modifier.isPrivate(room.getModifiers()));
    }

    @Test
    public void xmppManager_hasDetachListenerMethod() throws Exception {
        Method m = XmppManager.class.getDeclaredMethod(
                "detachListener",
                org.jivesoftware.smack.AbstractXMPPConnection.class,
                Object.class);
        assertNotNull(m);
        // package-private so ConnectionManager can call it
        assertFalse(Modifier.isPrivate(m.getModifiers()));
    }

    @Test
    public void xmppManager_hasApplyRoomEventMethod() throws Exception {
        Method m = XmppManager.class.getDeclaredMethod("applyRoomEvent", org.json.JSONObject.class);
        assertNotNull(m);
        assertTrue(Modifier.isPrivate(m.getModifiers()));
    }

    @Test
    public void connectionManager_hasAttachMessageListenerMethod() throws Exception {
        Method m = ConnectionManager.class.getDeclaredMethod(
                "attachMessageListener",
                org.jivesoftware.smack.AbstractXMPPConnection.class);
        assertNotNull(m);
        assertTrue(Modifier.isPrivate(m.getModifiers()));
    }

    @Test
    public void connectionManager_hasConnectionListenerField() throws Exception {
        Field f = ConnectionManager.class.getDeclaredField("connectionListener");
        assertEquals("org.jivesoftware.smack.ConnectionListener", f.getType().getName());
        assertTrue(Modifier.isPrivate(f.getModifiers()));
        assertTrue(Modifier.isFinal(f.getModifiers()));
    }

    @Test
    public void xmppManager_hasInvitationListenerField() throws Exception {
        Field f = XmppManager.class.getDeclaredField("invitationListener");
        assertEquals("org.jivesoftware.smackx.muc.InvitationListener", f.getType().getName());
    }

    @Test
    public void connectionManager_hasWatchdogReconnectMethods() throws Exception {
        // Critical reconnect contract: these names are used by internal flow.
        assertNotNull(ConnectionManager.class.getDeclaredMethod("ensureConnected"));
        assertNotNull(ConnectionManager.class.getDeclaredMethod("enableAutoReconnect",
                org.jivesoftware.smack.AbstractXMPPConnection.class));
        assertNotNull(ConnectionManager.class.getDeclaredMethod("startWatchdog"));
    }

    @Test
    public void listenerRegistry_hasAttachCoreListeners() throws Exception {
        Method m = XmppListenerRegistry.class.getDeclaredMethod(
                "attachCoreListeners",
                org.jivesoftware.smack.AbstractXMPPConnection.class,
                XmppManager.class);
        assertNotNull(m);
        assertTrue(Modifier.isStatic(m.getModifiers()) || Modifier.isPublic(m.getModifiers()));
    }

    @Test
    public void listenerRegistry_hasAttachInvitationListener() throws Exception {
        Method m = XmppListenerRegistry.class.getDeclaredMethod(
                "attachInvitationListener",
                org.jivesoftware.smack.AbstractXMPPConnection.class,
                XmppManager.class,
                org.jivesoftware.smack.AbstractXMPPConnection.class);
        assertNotNull(m);
    }

    @Test
    public void listenerRegistry_hasAttachConnectionListener() throws Exception {
        Method m = XmppListenerRegistry.class.getDeclaredMethod(
                "attachConnectionListener",
                org.jivesoftware.smack.AbstractXMPPConnection.class,
                org.jivesoftware.smack.ConnectionListener.class,
                org.jivesoftware.smack.AbstractXMPPConnection.class);
        assertNotNull(m);
    }
}
