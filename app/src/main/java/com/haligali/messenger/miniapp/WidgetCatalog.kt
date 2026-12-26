package com.haligali.messenger.miniapp

import android.content.Context

/**
 * Виджет — отдельная серверная сущность каталога (type="widget").
 *
 * Два варианта задаются сервером:
 *  - самостоятельный виджет: id = "<name>_widget", miniappId пустой;
 *  - виджет мини-приложения: miniappId указывает на родительское приложение.
 *
 * В APK нет встроенного списка виджетов: всё приходит из /api/v1/widgets.
 */
data class WidgetManifest(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val description: String = "",
    val url: String,
    val openUrl: String = "",
    val miniappId: String = "",
    val widgetKind: String = "",
    val permissions: List<String> = emptyList(),
    val icon: String = "",
    val photo: String = "",
    val category: String = "",
    val tags: List<String> = emptyList(),
    val defaultVisible: Boolean = false,
    val ratingAvg: Double = -1.0,
    val ratingCount: Int = 0,
    val installs: Int = 0,
    val users: Int = 0
) {
    fun toMiniAppManifest(useOpenUrl: Boolean = false): MiniAppManifest = MiniAppManifest(
        id = id,
        title = title.ifBlank { id },
        subtitle = subtitle,
        description = description,
        type = "web",
        url = if (useOpenUrl && openUrl.isNotBlank()) openUrl else url,
        permissions = permissions,
        icon = icon,
        photo = photo,
        ratingAvg = ratingAvg,
        ratingCount = ratingCount,
        installs = installs,
        users = users,
        fullscreen = true,
        category = category,
        tags = tags
    )
}

private fun CatalogApi.CatalogItem.toWidgetManifest(): WidgetManifest = WidgetManifest(
    id = id,
    title = title,
    subtitle = subtitle,
    description = description,
    url = url,
    openUrl = openUrl,
    miniappId = miniappId,
    widgetKind = widgetKind,
    permissions = permissions,
    icon = icon,
    photo = photo,
    category = category,
    tags = tags,
    defaultVisible = defaultVisible,
    ratingAvg = ratingAvg,
    ratingCount = ratingCount,
    installs = installsCount,
    users = usersCount
)

object WidgetCatalog {
    private const val PREFS = "widget_catalog"
    private const val KEY_JSON = "json"
    private const val KEY_TS = "ts"
    private const val TTL_MS = 5 * 60 * 1000L

    fun parse(body: String?): List<WidgetManifest> {
        if (body.isNullOrBlank()) return emptyList()
        val page = CatalogApi.parsePage(body) ?: return emptyList()
        return page.items.filter { it.type == "widget" }.map { it.toWidgetManifest() }
    }

    fun loadCached(context: Context, allowStale: Boolean = false): List<WidgetManifest>? {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = sp.getString(KEY_JSON, null) ?: return null
        val ts = sp.getLong(KEY_TS, 0L)
        if (!allowStale && System.currentTimeMillis() - ts > TTL_MS) return null
        return parse(json)
    }

    fun save(context: Context, body: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, body)
            .putLong(KEY_TS, System.currentTimeMillis())
            .apply()
    }

    fun fetch(context: Context, force: Boolean = false): List<WidgetManifest> {
        if (!force) loadCached(context)?.let { return it }
        val res = CatalogApi.fetchWidgetsRawSync(context)
        if (res.code in 200..299) {
            save(context, res.body)
            return parse(res.body)
        }
        return loadCached(context, allowStale = true) ?: emptyList()
    }
}

object WidgetRegistry {
    @Volatile
    var widgets: List<WidgetManifest> = emptyList()
        private set

    private var loaded = false

    fun loadCached(context: Context) {
        if (loaded) return
        WidgetCatalog.loadCached(context, allowStale = true)?.let {
            widgets = it
            loaded = true
        }
    }

    fun refresh(context: Context, force: Boolean = true, onUpdated: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        Thread({
            if (!loaded) {
                WidgetCatalog.loadCached(appCtx, allowStale = true)?.let { widgets = it }
            }
            val fresh = try { WidgetCatalog.fetch(appCtx, force) } catch (_: Exception) { emptyList() }
            if (fresh.isNotEmpty() || widgets.isEmpty()) widgets = fresh
            loaded = true
            try { onUpdated?.invoke() } catch (_: Throwable) {}
        }, "widget-catalog").start()
    }

    fun byId(id: String): WidgetManifest? = widgets.firstOrNull { it.id == id }

    fun defaultIds(): List<String> = widgets.filter { it.defaultVisible }.map { it.id }

    fun widgetForMiniapp(appId: String): WidgetManifest? =
        widgets.firstOrNull { it.miniappId == appId }

    /** Открывает виджет: самостоятельный — по openUrl/url, привязанный — по openUrl приложения. */
    fun open(context: Context, widget: WidgetManifest) {
        val target = widget.toMiniAppManifest(useOpenUrl = true)
        if (target.url.isBlank()) return
        MiniAppRegistry.openManifest(context, target)
    }

    @JvmStatic
    fun openById(context: Context, id: String) {
        val w = byId(id) ?: return
        open(context, w)
    }

    /**
     * Открывает виджет по id; если каталог виджетов ещё не загружен —
     * собирает временный манифест из данных карточки каталога (openUrl/url).
     * Нужен, чтобы виджет из ленты «Боты и приложения» открывался сразу.
     */
    @JvmStatic
    fun openOrFallback(context: Context, id: String, title: String, openUrl: String, url: String) {
        loadCached(context)
        val w = byId(id)
        if (w != null) {
            open(context, w)
            return
        }
        val target = openUrl.trim().ifEmpty { url.trim() }
        if (target.isEmpty()) return
        val manifest = WidgetManifest(
            id = id,
            title = title.ifBlank { id },
            url = url.trim(),
            openUrl = openUrl.trim(),
            widgetKind = "standalone"
        )
        open(context, manifest)
    }
}
