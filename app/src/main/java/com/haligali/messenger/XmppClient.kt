package com.haligali.messenger

/**
 * Narrow client contract for new code (P1-03).
 *
 * Goal: UI/domain code should depend on this interface, not on XmppManager singleton.
 * This is a migration seam; XmppManager remains the current implementation behind adapter.
 */
interface XmppClient {
    fun addListener(listener: XmppManager.XmppListener)
    fun removeListener(listener: XmppManager.XmppListener)
    fun isConnected(): Boolean
    fun ownBareJid(): String?
}
