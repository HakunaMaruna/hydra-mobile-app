package com.haligali.messenger.core.model

/**
 * Устойчивая идентичность сообщения (P3-01).
 *
 * Модель отделяет transport/server ID от локального ID, чтобы будущий код мог
 * безопасно дедуплицировать сообщения без привязки к legacy `Message`/Room entities.
 *
 * @property stanzaId Серверный/протокольный ID (XMPP stanza-id / origin-id), если известен.
 * @property localId Локальный ID (outbox/UI/БД), если известен.
 * @property chatJid Bare JID чата-владельца сообщения.
 * @property senderJid Bare JID отправителя, если известен.
 */
data class MessageIdentity(
    val stanzaId: String? = null,
    val localId: String? = null,
    val chatJid: String = "",
    val senderJid: String? = null
) {
    /**
     * Стабильный ключ для дедупликации: предпочитает stanzaId, затем localId.
     *
     * @return Непустой ключ или `null`, если идентификаторов нет.
     */
    fun stableKey(): String? {
        val stanza = stanzaId?.trim().orEmpty()
        if (stanza.isNotEmpty()) return "stanza:$stanza"
        val local = localId?.trim().orEmpty()
        if (local.isNotEmpty()) return "local:$local"
        return null
    }
}
