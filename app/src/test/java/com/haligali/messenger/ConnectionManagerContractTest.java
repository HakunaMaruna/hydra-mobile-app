package com.haligali.messenger;

import org.junit.Test;
import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Structural contract for P2-X3 (ConnectionManager reconnect/backoff/state extraction).
 *
 * Purpose: lock the extracted API surface so future refactors don't silently drop
 * reconnect/listener wiring methods. Behavior is verified by CI compile + unit tests.
 */
public class ConnectionManagerContractTest {

    @Test
    public void hasConnectAndRegisterApi() throws Exception {
        assertNotNull(ConnectionManager.class.getDeclaredMethod(
                "connectAndLogin", String.class, String.class, XmppManager.Result.class));
        assertNotNull(ConnectionManager.class.getDeclaredMethod(
                "register", String.class, String.class, XmppManager.Result.class));
    }

    @Test
    public void hasConnectionListenerField() throws Exception {
        Field f = ConnectionManager.class.getDeclaredField("connectionListener");
        assertTrue(Modifier.isPrivate(f.getModifiers()) || Modifier.isFinal(f.getModifiers()));
    }

    @Test
    public void hasAttachMessageListener() throws Exception {
        Method m = ConnectionManager.class.getDeclaredMethod(
                "attachMessageListener", org.jivesoftware.smack.AbstractXMPPConnection.class);
        assertNotNull(m);
    }
}
