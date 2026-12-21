package com.haligali.messenger.core.model

/**
 * Устойчивая идентичность чата (P3-01, domain/core seam).
 *
 * @property bareJid Нормализованный bare JID чата (без resource). Пустая строка недопустима
 * для реального чата, но модель не бросает исключение, чтобы не ломать legacy-wiring позже.
 * @property type Доменный тип чата.
 * @property serverId Опциональный серверный/внешний идентификатор (если отличается от JID).
 */
data class ChatIdentity(
    val bareJid: String,
    val type: ChatType = ChatType.UNKNOWN,
    val serverId: String? = null
) {
    /**
     * Признак, что идентичность выглядит пригодной для маршрутизации/хранения.
     *
     * Это чистая проверка без I/O и без привязки к Smack/Android.
     */
    val isValid: Boolean
        get() = bareJid.isNotBlank()
}
