package com.haligali.messenger.data

import com.haligali.messenger.model.Conversation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Реактивное состояние [ChatStore] в виде [StateFlow] (remediation 2.2.3).
 *
 * <p>Заменяет ручной кэш/подписки на `StoreListener`: UI-экран подписывается
 * через [observe] (или напрямую на [conversations] / [version] из Kotlin) и
 * получает обновления на главном потоке. [ChatStore] вызывает [onChanged] из
 * [ChatStore.notifyChanged] и обновляет [conversations] при каждом изменении.</p>
 */
object ChatStoreFlows {

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    @JvmStatic
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()

    private val _version = MutableStateFlow(0L)
    /** Монотонно растёт при каждом изменении стора; удобно для per-chat экранов. */
    @JvmStatic
    val version: StateFlow<Long> = _version.asStateFlow()

    // Ленивая инициализация: юнит-тесты на JVM не должны трогать Main dispatcher.
    private val observeScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @JvmStatic
    fun setConversations(list: List<Conversation>): List<Conversation> {
        _conversations.value = list
        return list
    }

    @JvmStatic
    fun onChanged() {
        _version.value = _version.value + 1L
    }

    /**
     * Java-совместимая подписка: [onChange] вызывается на главном потоке после
     * каждого изменения стора. Закройте возвращённый handle в onPause/onStop.
     */
    @JvmStatic
    fun observe(onChange: Runnable): AutoCloseable {
        val job: Job = observeScope.launch {
            version.drop(1).collect { onChange.run() }
        }
        return AutoCloseable { job.cancel() }
    }
}
