package com.haligali.messenger

import com.haligali.messenger.util.DiagLog
import org.jivesoftware.smack.AbstractXMPPConnection
import org.jivesoftware.smack.filter.StanzaTypeFilter
import org.jivesoftware.smackx.muc.MultiUserChatManager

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
}
