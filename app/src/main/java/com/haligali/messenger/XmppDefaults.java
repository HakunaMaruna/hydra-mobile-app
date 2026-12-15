package com.haligali.messenger;

/**
 * Built-in XMPP server configuration. Users only enter their login
 * (the local part of the JID); the server/host is fixed in the build.
 *
 * For the public demo build this points to the Hydra VPS.
 */
public final class XmppDefaults {
    /** XMPP domain (users see only the localpart). */
    public static final String XMPP_DOMAIN = "localhost";
    /** Server host (DNS name matching the TLS certificate; audit #1). */
    public static final String XMPP_HOST = "xmpp.hydrachat.online";
    public static final int XMPP_PORT = 5222;
    public static final String RESOURCE = "hydra";

    private XmppDefaults() {}
}
