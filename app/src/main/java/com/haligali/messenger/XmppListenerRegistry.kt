package com.haligali.messenger

import com.haligali.messenger.util.DiagLog
import org.jivesoftware.smack.AbstractXMPPConnection
import org.jivesoftware.smack.ConnectionListener
import org.jivesoftware.smack.filter.StanzaTypeFilter
import org.jivesoftware.smackx.muc.MultiUserChatManager

/**
 * Central place for core stanza/connection listener wiring (P2-X4).
 *
 * Why this exists:
 * - XmppManager/ConnectionManager used to wire listeners manually.
 * - Registration order and detach-before-attach are behavior-critical during reconnect
 *   (duplicate listeners => duplicate message processing / room event side effects).
 *
 * This helper keeps the same attach order/guards as before extraction.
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

    /**
     * Attaches invitation listener once per connection identity.
     *
     * XEP-0198 resume can re-run attach on the same connection object; guard prevents
     * duplicate invitation callbacks.
     *
     * @return connection to store as "attachedFor" (same as before).
     */
    @JvmStatic
    fun attachInvitationListener(
        connection: AbstractXMPPConnection,
        xmpp: XmppManager,
        attachedFor: AbstractXMPPConnection?
    ): AbstractXMPPConnection {
        if (attachedFor === connection) return connection
        try {
            MultiUserChatManager.getInstanceFor(connection)
                .addInvitationListener(xmpp.invitationListener)
        } catch (t: Throwable) {
            // Listener registration failure must not break reconnect flow.
            DiagLog.w("MUC", "invitation listener: $t")
        }
        return connection
    }

    /**
     * Attaches [ConnectionListener] once per connection identity (P2-X4).
     *
     * ConnectionManager creates a new XMPPTCPConnection per connect attempt; guard prevents
     * accidental double-add on the same object while keeping behavior unchanged.
     *
     * @return connection to store as "attachedFor".
     */
    @JvmStatic
    fun attachConnectionListener(
        connection: AbstractXMPPConnection,
        listener: ConnectionListener,
        attachedFor: AbstractXMPPConnection?
    ): AbstractXMPPConnection {
        if (attachedFor === connection) return connection
        connection.addConnectionListener(listener)
        return connection
    }
}
