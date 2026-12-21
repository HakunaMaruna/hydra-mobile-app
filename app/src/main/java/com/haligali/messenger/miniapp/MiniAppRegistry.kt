package com.haligali.messenger.miniapp

import android.content.Context

object MiniAppRegistry {
    // Встроенные нативные мини-приложения.
    val apps: List<MiniApp> = listOf(WeatherMiniApp)

    // Каталог (метаданные) загружается лениво.
    @Volatile
    var manifests: List<MiniAppManifest> = MiniAppCatalog.fallback()
        private set

    fun byId(id: String): MiniApp? = apps.firstOrNull { it.id == id }

    fun open(context: Context, id: String) {
        byId(id)?.open(context)
    }

    /** Обновляет каталог в фоне (не блокирует UI). */
    fun refreshCatalog(context: Context) {
        Thread {
            manifests = MiniAppCatalog.fetch()
        }.start()
    }
}
