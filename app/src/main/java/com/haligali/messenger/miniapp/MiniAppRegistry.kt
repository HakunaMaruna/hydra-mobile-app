package com.haligali.messenger.miniapp

import android.content.Context

object MiniAppRegistry {
    private const val PREFS = "miniapp_installed"
    private const val KEY_IDS = "ids"

    /** Старые id мини-приложений, переименованные на сервере/в манифесте.
     *  Нужны, чтобы уже установленные у пользователя записи и устаревшие
     *  элементы каталога продолжали открываться. */
    private val LEGACY_IDS = mapOf("botfather" to "botfather_app")

    private fun normalizeId(id: String): String = LEGACY_IDS[id] ?: id

    private fun prefsName(context: Context): String {
        val user = try { com.haligali.messenger.XmppManager.get(context).ownLocalpart() } catch (_: Throwable) { "" }
        return if (user.isNotEmpty()) "${PREFS}_$user" else PREFS
    }

    fun installedIds(context: Context): Set<String> {
        val sp = context.getSharedPreferences(prefsName(context), Context.MODE_PRIVATE)
        if (!sp.contains(KEY_IDS)) {
            // Миграция: если пользователь уже добавлял виджеты, считаем эти apps "установленными".
            val user = try { com.haligali.messenger.XmppManager.get(context).ownLocalpart() } catch (_: Throwable) { "" }
            val widgetPrefs = if (user.isNotEmpty()) "miniapp_widgets_$user" else "miniapp_widgets"
            val wRaw = context.getSharedPreferences(widgetPrefs, Context.MODE_PRIVATE).getString("visible", null)
            val seeded = if (wRaw != null) {
                wRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
            } else mutableSetOf()
            // Ничего не сеем по умолчанию для новых аккаунтов.
            sp.edit().putString(KEY_IDS, seeded.joinToString(",")).apply()
            return seeded
        }
        val raw = sp.getString(KEY_IDS, null) ?: return emptySet()
        return raw.split(',').map { normalizeId(it.trim()) }.filter { it.isNotEmpty() }.toSet()
    }

    fun isInstalled(context: Context, id: String): Boolean = installedIds(context).contains(normalizeId(id))

    fun install(context: Context, id: String) {
        val ids = installedIds(context).toMutableSet()
        if (ids.add(normalizeId(id))) {
            context.getSharedPreferences(prefsName(context), Context.MODE_PRIVATE)
                .edit().putString(KEY_IDS, ids.joinToString(",")).apply()
        }
    }

    fun uninstall(context: Context, id: String) {
        val ids = installedIds(context).toMutableSet()
        if (ids.remove(normalizeId(id))) {
            context.getSharedPreferences(prefsName(context), Context.MODE_PRIVATE)
                .edit().putString(KEY_IDS, ids.joinToString(",")).apply()
        }
    }

    fun installedApps(context: Context): List<MiniApp> {
        val ids = installedIds(context)
        if (ids.isEmpty()) return emptyList()
        return ids.mapNotNull { byId(it) }
    }

    // Нативных мини-приложений нет: все мини-приложения — веб (WebMiniApp).
    val apps: List<MiniApp> = emptyList()

    // Каталог (метаданные) загружается лениво.
    @Volatile
    var manifests: List<MiniAppManifest> = MiniAppCatalog.fallback()
        private set

    fun manifest(id: String): MiniAppManifest? {
        val normalized = normalizeId(id)
        return manifests.firstOrNull { it.id == normalized }
    }

    fun hasPermission(id: String, permission: MiniAppPermission): Boolean =
        MiniAppPermissions.has(manifest(id), permission)

    fun byId(id: String): MiniApp? {
        val normalized = normalizeId(id)
        apps.firstOrNull { it.id == normalized }?.let { return it }
        // Веб-мини-приложение создаётся по манифесту.
        val m = manifest(normalized) ?: return null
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
        val normalized = normalizeId(id)
        val app = byId(normalized) ?: return
        install(context, normalized)
        // Защита от падения экрана приложения при запуске мини-аппа
        // (например, если WebView/манифест вернули неожиданное состояние):
        // лучше показать сообщение и остаться в чате, чем закрыть приложение.
        try {
            app.open(context)
        } catch (e: RuntimeException) {
            com.haligali.messenger.util.DiagLog.w("MINIAPP", "open failed id=$normalized: $e")
            android.widget.Toast.makeText(
                context.applicationContext,
                com.haligali.messenger.R.string.miniapp_open_failed,
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** Открывает мини-приложение по манифесту, даже если каталог ещё не попал в manifests. */
    fun openManifest(context: Context, manifest: MiniAppManifest) {
        install(context, manifest.id)
        WebMiniApp(manifest).open(context)
    }

    /** Собрать манифест из серверного элемента каталога (для кнопок запуска в комнате). */
    @JvmStatic
    fun manifestFromCatalog(item: CatalogApi.CatalogItem): MiniAppManifest {
        return MiniAppManifest(
            id = item.id,
            title = item.title.ifBlank { item.id },
            subtitle = item.subtitle,
            description = item.description,
            type = if (item.type == "miniapp") "web" else item.type,
            url = item.url,
            permissions = item.permissions,
            featured = item.isFeatured,
            recommended = item.isRecommended,
            icon = item.icon,
            photo = item.photo,
            ratingAvg = item.ratingAvg,
            ratingCount = item.ratingCount,
            commentsCount = item.commentsCount,
            users = item.usersCount,
            installs = item.installsCount,
            fullscreen = true,
            category = item.category,
            tags = item.tags,
            badges = item.badges,
            screenshots = item.screenshots
        )
    }

    /** Запуск приложения из каталога/комнаты без опоры на локальный manifests. */
    @JvmStatic
    fun openCatalogItem(context: Context, item: CatalogApi.CatalogItem) {
        openManifest(context, manifestFromCatalog(item))
    }

    /** Обновляет каталог в фоне (не блокирует UI): сначала кэш, затем сеть. */
    fun refreshCatalog(context: Context) {
        refreshCatalog(context, force = false, onUpdated = null)
    }

    /** Форс-обновление каталога (при открытии каталога mini-app). */
    fun refreshCatalogForce(context: Context) {
        refreshCatalog(context, force = true, onUpdated = null)
    }

    /** Форс-обновление с callback (вызов на worker thread). */
    fun refreshCatalogForce(context: Context, onUpdated: () -> Unit) {
        refreshCatalog(context, force = true, onUpdated = onUpdated)
    }

    private fun refreshCatalog(context: Context, force: Boolean, onUpdated: (() -> Unit)?) {
        Thread {
            MiniAppCatalog.loadCached(context, allowStale = true)?.let { manifests = it }
            manifests = if (force) MiniAppCatalog.fetchForce(context) else MiniAppCatalog.fetch(context)
            try { onUpdated?.invoke() } catch (_: Throwable) {}
        }.start()
    }
}
