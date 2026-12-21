package com.haligali.messenger;

import org.junit.Test;
import static org.junit.Assert.*;

import java.lang.reflect.Modifier;

/**
 * Structural contract for P1-03 XmppClient seam.
 * Ensures adapter/iface exist without changing XmppManager behavior.
 */
public class XmppClientContractTest {

    @Test
    public void xmppClient_isInterface() {
        assertTrue(XmppClient.class.isInterface());
    }

    @Test
    public void adapter_implementsXmppClient() {
        assertTrue(XmppClient.class.isAssignableFrom(XmppManagerClientAdapter.class));
        assertFalse(Modifier.isAbstract(XmppManagerClientAdapter.class.getModifiers()));
    }

    @Test
    public void xmppClient_hasMinimalMethods() throws Exception {
        assertNotNull(XmppClient.class.getMethod("addListener", XmppManager.XmppListener.class));
        assertNotNull(XmppClient.class.getMethod("removeListener", XmppManager.XmppListener.class));
        assertNotNull(XmppClient.class.getMethod("isConnected"));
        assertNotNull(XmppClient.class.getMethod("ownBareJid"));
    }
}
