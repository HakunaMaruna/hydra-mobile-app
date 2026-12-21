package com.haligali.messenger.util

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Корутинные хелперы для замещения шаблона `new Thread(...) { ... }.start()`
 * и `Handler.post(...) { ... }` (remediation 2.2.2).
 * <p>
 * Принимают {@link Runnable}, поэтому из Java код пишется как обычная лямбда:
 * <pre>
 * CoroutineHelper.background(() -> {
 *     // долгая работа (сеть, диск)
 *     String result = loadData();
 *     CoroutineHelper.main(() -> {
 *         // обновить UI
 *         show(result);
 *     });
 * });
 * </pre>
 */
object CoroutineHelper {
    private val scope = CoroutineScope(Job() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    @JvmStatic
    fun background(block: Runnable) {
        scope.launch(Dispatchers.IO) { block.run() }
    }

    @JvmStatic
    fun main(block: Runnable) {
        scope.launch(Dispatchers.Main) { block.run() }
    }

    @JvmStatic
    fun postMain(block: Runnable) {
        mainHandler.post(block)
    }

    @JvmStatic
    fun postMainDelayed(delayMillis: Long, block: Runnable) {
        mainHandler.postDelayed(block, delayMillis)
    }

    @JvmStatic
    fun cancelAll() {
        scope.coroutineContext[Job]?.cancel()
    }
}
