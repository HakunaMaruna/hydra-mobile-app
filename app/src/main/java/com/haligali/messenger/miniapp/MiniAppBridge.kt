package com.haligali.messenger.miniapp

import android.content.Context

/**
 * Мост между мини-приложением и приложением Hydra.
 * Даёт безопасный доступ к пользователю, чату и отправке сообщений.
 */
interface MiniAppBridge {
    val userId: String?
    val permissions: List<String>
    fun hasPermission(permission: MiniAppPermission): Boolean
    fun currentChat(): String?
    fun sendMessage(text: String): Boolean
}

/**
 * Рабочая реализация моста для встроенных мини-приложений.
 * Отправка сообщений идёт только при наличии разрешения CHAT и chatId.
 */
class SimpleMiniAppBridge(
    private val context: Context,
    override val userId: String?,
    private val chatId: String?,
    override val permissions: List<String> = emptyList()
) : MiniAppBridge {
    override fun hasPermission(permission: MiniAppPermission): Boolean =
        permissions.contains(permission.key)

    override fun currentChat(): String? = chatId

    override fun sendMessage(text: String): Boolean {
        if (!hasPermission(MiniAppPermission.CHAT)) return false
        val target = chatId ?: return false
        if (text.isBlank()) return false
        return try {
            com.haligali.messenger.XmppManager.get(context).sendMessage(target, text)
        } catch (t: Throwable) {
            false
        }
    }
}

object MiniAppBridges {
    fun create(
        context: Context,
        chatId: String? = null,
        permissions: List<String> = emptyList()
    ): MiniAppBridge {
        val user = try { com.haligali.messenger.XmppManager.get(context).ownBareJid() } catch (t: Throwable) { null }
        return SimpleMiniAppBridge(context, user, chatId, permissions)
    }
}