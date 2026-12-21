package com.haligali.messenger

import org.jivesoftware.smack.AbstractXMPPConnection
import org.jivesoftware.smack.filter.StanzaTypeFilter

/**
 * Central place for core stanza listener wiring (P2-X4).
 *
 * Why this exists:
 * - XmppManager used to expose listener fields and ConnectionManager manually re-attached them.
 * - Registration order and detach-before-attach are behavior-critical during reconnect
 *   (duplicate listeners => duplicate message processing / room event side effects).
 *
 * This helper keeps the exact same attach order as before extraction.
 */
object XmppListenerRegistry {

    /**
     * Re-attaches core listeners on [connection].
     *
     * Order is intentional and preserved:
     * 1) messageListener (MESSAGE)
     * 2) presenceListener (PRESENCE)
     * 3) roomEventsListener (MESSAGE)
     */
    @JvmStatic
    fun attachCoreListeners(connection: AbstractXMPPConnection, xmpp: XmppManager) {
        // Detach first to avoid duplicate delivery after reconnect/resume.
        xmpp.detachListener(connection, xmpp.messageListener)
        connection.addAsyncStanzaListener(xmpp.messageListener, StanzaTypeFilter.MESSAGE)

        xmpp.detachListener(connection, xmpp.presenceListener)
        connection.addAsyncStanzaListener(xmpp.presenceListener, StanzaTypeFilter.PRESENCE)

        xmpp.detachListener(connection, xmpp.roomEventsListener)
        connection.addAsyncStanzaListener(xmpp.roomEventsListener, StanzaTypeFilter.MESSAGE)
    }
}
