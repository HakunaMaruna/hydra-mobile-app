package com.haligali.messenger.miniapp

import android.content.Context

/**
 * Мост между мини-приложением и приложением Hydra.
 * Даёт безопасный доступ к пользователю, чату и отправке сообщений.
 */
interface MiniAppBridge {
    val userId: String?
    fun currentChat(): String?
    fun sendMessage(text: String): Boolean
}

/**
 * Простая реализация моста для встроенных мини-приложений.
 */
class SimpleMiniAppBridge(
    override val userId: String?,
    private val chatId: String?
) : MiniAppBridge {
    override fun currentChat(): String? = chatId
    override fun sendMessage(text: String): Boolean = false
}

object MiniAppBridges {
    fun create(context: Context, chatId: String? = null): MiniAppBridge {
        val user = try { com.haligali.messenger.XmppManager.get(context).ownBareJid() } catch (t: Throwable) { null }
        return SimpleMiniAppBridge(user, chatId)
    }
}
