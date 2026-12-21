package com.haligali.messenger.util

import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smackx.mam.element.MamElements

/**
 * Pure helpers for MAM/archive processing (P2-X5).
 *
 * Keep logic identical to legacy XmppManager behavior: prefer forwarded stanza-id,
 * fallback to MAM result id, never throw.
 */
object MamArchiveHelper {

    /**
     * Stable dedupe key for one MAM result.
     *
     * Re-sent copies share stanza-id but may get fresh archive id/ciphertext; keying by
     * stanza-id avoids duplicates consuming page/fetch budget.
     */
    @JvmStatic
    fun stanzaKey(r: MamElements.MamResultExtension?): String? {
        try {
            val fwd = r?.forwarded?.forwardedStanza as? Message
            val stanzaId = fwd?.stanzaId
            if (!stanzaId.isNullOrEmpty()) return stanzaId
        } catch (_: Throwable) {
            // Fall back to archive result id (legacy behavior).
        }
        return try {
            r?.id
        } catch (_: Throwable) {
            null
        }
    }
}
