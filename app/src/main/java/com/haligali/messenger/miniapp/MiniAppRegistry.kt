package com.haligali.messenger.miniapp

import android.content.Context

object MiniAppRegistry {
    // Нативных мини-приложений нет: все мини-приложения — веб (WebMiniApp).
    val apps: List<MiniApp> = emptyList()

    // Каталог (метаданные) загружается лениво.
    @Volatile
    var manifests: List<MiniAppManifest> = MiniAppCatalog.fallback()
        private set

    fun manifest(id: String): MiniAppManifest? =
        manifests.firstOrNull { it.id == id }

    fun hasPermission(id: String, permission: MiniAppPermission): Boolean =
        MiniAppPermissions.has(manifest(id), permission)

    fun byId(id: String): MiniApp? {
        apps.firstOrNull { it.id == id }?.let { return it }
        // Веб-мини-приложение создаётся по манифесту.
        val m = manifest(id) ?: return null
        if (m.type.equals("web", ignoreCase = true)) {
            return WebMiniApp(m)
        }
        return null
    }

    fun availableApps(): List<MiniApp> {
        val native = apps.filter { manifest(it.id)?.let { true } ?: true }
        val web = manifests.filter { it.type.equals("web", ignoreCase = true) }
            .map { WebMiniApp(it) }
        return native + web
    }

    fun open(context: Context, id: String) {
        byId(id)?.open(context)
    }

    /** Обновляет каталог в фоне (не блокирует UI): сначала кэш, затем сеть. */
    fun refreshCatalog(context: Context) {
        Thread {
            MiniAppCatalog.loadCached(context)?.let { manifests = it }
            manifests = MiniAppCatalog.fetch(context)
        }.start()
    }
}
