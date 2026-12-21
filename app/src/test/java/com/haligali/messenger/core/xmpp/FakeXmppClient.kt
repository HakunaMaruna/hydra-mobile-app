package com.haligali.messenger.core.xmpp

import com.haligali.messenger.XmppClient
import com.haligali.messenger.XmppManager
import com.haligali.messenger.model.Msg
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.jvm.Volatile

/**
 * Тестовый double для [XmppClient] (P5-03).
 *
 * Зачем: новый код зависит от узкого контракта XmppClient, а не от синглтона
 * XmppManager. Этот fake даёт детерминированное поведение в JVM-тестах без
 * Smack/Android/сети.
 *
 * Возможности:
 * - флаги состояния: [connectedFlag], [ownBareJidValue];
 * - запись вызовов add/remove listener (очереди/счётчики) для проверок;
 * - снимок текущих listener'ов;
 * - хелперы fire* для ручной доставки событий подписчикам.
 *
 * Потокобезопасность: список listener'ов — CopyOnWriteArrayList (как в XmppManager),
 * чтобы поведение при доставке событий было близким к реальному.
 */
class FakeXmppClient : XmppClient {

    /** Текущее значение, которое вернёт [isConnected]. Управляется тестом. */
    @Volatile
    var connectedFlag: Boolean = false

    /** Текущее значение, которое вернёт [ownBareJid]. Управляется тестом. */
    @Volatile
    var ownBareJidValue: String? = null

    /** Зарегистрированные listener'ы (реальный список, как в контракте). */
    private val listeners: CopyOnWriteArrayList<XmppManager.XmppListener> = CopyOnWriteArrayList()

    /** История вызовов [addListener] в порядке вызова (очередь). */
    val addedListeners: MutableList<XmppManager.XmppListener> = mutableListOf()

    /** История вызовов [removeListener] в порядке вызова (очередь). */
    val removedListeners: MutableList<XmppManager.XmppListener> = mutableListOf()

    /** Сколько раз вызывали [addListener]. */
    val addListenerCalls: Int
        get() = synchronized(addedListeners) { addedListeners.size }

    /** Сколько раз вызывали [removeListener]. */
    val removeListenerCalls: Int
        get() = synchronized(removedListeners) { removedListeners.size }

    override fun addListener(listener: XmppManager.XmppListener) {
        // Как в XmppManager: add без дедупликации (контракт не запрещает повторы).
        listeners.add(listener)
        synchronized(addedListeners) { addedListeners.add(listener) }
    }

    override fun removeListener(listener: XmppManager.XmppListener) {
        listeners.remove(listener)
        synchronized(removedListeners) { removedListeners.add(listener) }
    }

    override fun isConnected(): Boolean = connectedFlag

    override fun ownBareJid(): String? = ownBareJidValue

    /** Снимок текущих подписчиков (для проверок без мутации внутреннего списка). */
    fun listenersSnapshot(): List<XmppManager.XmppListener> = listeners.toList()

    /** Удобный счётчик активных подписчиков. */
    fun listenerCount(): Int = listeners.size

    /** Сброс состояния/истории — удобно переиспользовать fake между сценариями. */
    fun clear() {
        listeners.clear()
        synchronized(addedListeners) { addedListeners.clear() }
        synchronized(removedListeners) { removedListeners.clear() }
        connectedFlag = false
        ownBareJidValue = null
    }

    // --- Хелперы доставки событий (эмулируют поведение XmppManager) ---

    /** Доставить onConnected всем текущим listener'ам. */
    fun fireConnected(jid: String) {
        for (l in listeners) l.onConnected(jid)
    }

    /** Доставить onDisconnected всем текущим listener'ам. */
    fun fireDisconnected(reason: String) {
        for (l in listeners) l.onDisconnected(reason)
    }

    /** Доставить onMessage всем текущим listener'ам. */
    fun fireMessage(msg: Msg) {
        for (l in listeners) l.onMessage(msg)
    }

    /** Доставить onKeyUpdate всем текущим listener'ам. */
    fun fireKeyUpdate(peer: String) {
        for (l in listeners) l.onKeyUpdate(peer)
    }

    /** Доставить onError всем текущим listener'ам. */
    fun fireError(message: String) {
        for (l in listeners) l.onError(message)
    }

    /** Доставить onSocialChanged (default-метод интерфейса) всем listener'ам. */
    fun fireSocialChanged() {
        for (l in listeners) l.onSocialChanged()
    }

    /** Доставить onEncryptionChanged (default-метод интерфейса) всем listener'ам. */
    fun fireEncryptionChanged(peer: String, on: Boolean) {
        for (l in listeners) l.onEncryptionChanged(peer, on)
    }
}
