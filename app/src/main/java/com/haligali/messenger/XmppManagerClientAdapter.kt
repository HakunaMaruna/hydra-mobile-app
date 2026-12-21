package com.haligali.messenger

/**
 * Adapter that exposes [XmppManager] behind [XmppClient] (P1-03).
 * Behavior unchanged: all calls delegate to existing manager.
 */
class XmppManagerClientAdapter(
    private val manager: XmppManager
) : XmppClient {

    override fun addListener(listener: XmppManager.XmppListener) {
        manager.addListener(listener)
    }

    override fun removeListener(listener: XmppManager.XmppListener) {
        manager.removeListener(listener)
    }

    override fun isConnected(): Boolean = manager.isConnected()

    override fun ownBareJid(): String? = manager.ownBareJid()
}
