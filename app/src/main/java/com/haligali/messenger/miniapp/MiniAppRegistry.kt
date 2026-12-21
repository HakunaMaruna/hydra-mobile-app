package com.haligali.messenger.miniapp

import android.content.Context

object MiniAppRegistry {
    // Встроенные нативные мини-приложения.
    val apps: List<MiniApp> = listOf(WeatherMiniApp)

    // Каталог (метаданные) загружается лениво.
    @Volatile
    var manifests: List<MiniAppManifest> = MiniAppCatalog.fallback()
        private set

    fun manifest(id: String): MiniAppManifest? =
        manifests.firstOrNull { it.id == id }

    fun hasPermission(id: String, permission: MiniAppPermission): Boolean =
        MiniAppPermissions.has(manifest(id), permission)

    fun byId(id: String): MiniApp? = apps.firstOrNull { it.id == id }

    fun availableApps(): List<MiniApp> =
        apps.filter { manifest(it.id)?.let { true } ?: true }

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
