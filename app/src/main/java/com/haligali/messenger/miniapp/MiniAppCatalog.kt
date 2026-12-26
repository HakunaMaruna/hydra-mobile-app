package com.haligali.messenger.miniapp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Каталог мини-приложений.
 * Сетевой запрос выполняется в фоне; при ошибке используется встроенный список.
 */
object MiniAppCatalog {
    const val CATALOG_URL = "https://hydrachat.online/miniapps/catalog.json"
    private const val PREFS = "miniapp_catalog"
    private const val KEY_JSON = "json"
    private const val KEY_TS = "ts"
    private const val TTL_MS = 5 * 60 * 1000L // 5 минут (быстрое появление новых mini-app)

    /** Читает кэшированный каталог (если не устарел). */
    fun loadCached(context: android.content.Context): List<MiniAppManifest>? {
        return loadCached(context, allowStale = false)
    }

    fun loadCached(context: android.content.Context, allowStale: Boolean): List<MiniAppManifest>? {
        val sp = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        val json = sp.getString(KEY_JSON, null) ?: return null
        val ts = sp.getLong(KEY_TS, 0L)
        if (!allowStale && System.currentTimeMillis() - ts > TTL_MS) return null
        return parse(json)
    }

    /** Сохраняет каталог в кэш. */
    fun saveCached(context: android.content.Context, json: String) {
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, json)
            .putLong(KEY_TS, System.currentTimeMillis())
            .apply()
    }

    fun parse(text: String?): List<MiniAppManifest> {
        if (text.isNullOrBlank()) return fallback()
        return try {
            val root = JSONObject(text)
            val arr = root.optJSONArray("apps") ?: JSONArray()
            val out = mutableListOf<MiniAppManifest>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                if (id.isEmpty()) continue
                val perms = mutableListOf<String>()
                val pa = o.optJSONArray("permissions")
                if (pa != null) {
                    for (j in 0 until pa.length()) perms.add(pa.optString(j))
                }
                val stats = o.optJSONObject("stats")
                val settings = mutableListOf<String>()
                val sa = o.optJSONArray("settings")
                if (sa != null) {
                    for (j in 0 until sa.length()) settings.add(sa.optString(j))
                }
                out.add(
                    MiniAppManifest(
                        id = id,
                        title = o.optString("title", id),
                        subtitle = o.optString("subtitle", ""),
                        description = o.optString("description", ""),
                        version = o.optString("version", "1.0"),
                        type = o.optString("type", "native"),
                        url = o.optString("url", ""),
                        permissions = perms,
                        featured = o.optBoolean("featured", false),
                    recommended = o.optBoolean("recommended", false),
                        icon = o.optString("icon", ""),
                        photo = o.optString("photo", ""),
                        ratingAvg = if (!o.isNull("ratingAvg")) o.optDouble("ratingAvg", -1.0)
                            else if (stats != null && !stats.isNull("ratingAvg")) stats.optDouble("ratingAvg", -1.0)
                            else if (stats != null && !stats.isNull("rating_avg")) stats.optDouble("rating_avg", -1.0)
                            else -1.0,
                        ratingCount = if (o.has("ratingCount")) o.optInt("ratingCount", 0)
                            else stats?.optInt("ratingCount", stats?.optInt("rating_count", 0) ?: 0) ?: 0,
                        commentsCount = if (o.has("commentsCount")) o.optInt("commentsCount", 0)
                            else stats?.optInt("commentsCount", stats?.optInt("comments_count", 0) ?: 0) ?: 0,
                        users = if (o.has("users")) o.optInt("users", 0)
                            else stats?.optInt("users", stats?.optInt("users_count", 0) ?: 0) ?: 0,
                        installs = if (o.has("installs")) o.optInt("installs", 0)
                            else stats?.optInt("installs", stats?.optInt("installs_count", 0) ?: 0) ?: 0,
                        settings = settings,
                        fullscreen = o.optBoolean("fullscreen", true),
                        category = o.optString("category", ""),
                        tags = jsonTags(o.optJSONArray("tags")),
                        badges = jsonTags(o.optJSONArray("badges")),
                        screenshots = jsonTags(o.optJSONArray("screenshots"))
                    )
                )
            }
            // VPN-индикатор встроен в клиент: даже старый кэш каталога
            // не должен прятать уже добавленный виджет.
            if (out.none { it.id == "vpn_indicator" }) {
                fallback().firstOrNull { it.id == "vpn_indicator" }?.let { out.add(it) }
            }
            if (out.isEmpty()) fallback() else out
        } catch (t: Throwable) {
            fallback()
        }
    }

    fun fetch(): List<MiniAppManifest> {
        return try {
            val conn = java.net.URL(CATALOG_URL).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "HydraApp/1.0")
            if (conn.responseCode !in 200..299) return fallback()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            parse(text)
        } catch (t: Throwable) {
            fallback()
        }
    }

    /** Сетевой запрос с сохранением результата в кэш (с дедупом по TTL). */
    fun fetch(context: android.content.Context): List<MiniAppManifest> {
        return fetch(context, force = false)
    }

    /** Форс-обновление каталога (для открытия каталога/публикации новых приложений). */
    fun fetchForce(context: android.content.Context): List<MiniAppManifest> {
        return fetch(context, force = true)
    }

    private fun fetch(context: android.content.Context, force: Boolean): List<MiniAppManifest> {
        if (!force) loadCached(context)?.let { return it }
        return try {
            val conn = java.net.URL(CATALOG_URL).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "HydraApp/1.0")
            conn.setRequestProperty("Cache-Control", "no-cache")
            if (conn.responseCode !in 200..299) return loadCached(context, allowStale = true) ?: fallback()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            saveCached(context, text)
            parse(text)
        } catch (t: Throwable) {
            loadCached(context, allowStale = true) ?: fallback()
        }
    }

    private fun jsonTags(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val t = arr.optString(i, "").trim()
            if (t.isNotEmpty() && t !in out) out.add(t)
        }
        return out
    }

    /** Элементы полки "Рекомендуемое" (бейдж recommended или флаг recommended). */
    fun recommended(list: List<MiniAppManifest>): List<MiniAppManifest> =
        list.filter { it.recommended || "recommended" in it.badges }

    /** Элементы выбранной категории (пустая категория — все элементы). */
    fun byCategory(list: List<MiniAppManifest>, category: String): List<MiniAppManifest> {
        if (category.isBlank()) return list
        return list.filter { it.category.equals(category, ignoreCase = true) }
    }

    /** По популярности (установки по убыванию). */
    fun popular(list: List<MiniAppManifest>): List<MiniAppManifest> =
        list.sortedByDescending { it.installs }

    /** По новизне (каталог от сервера уже отсортирован; здесь — исходный порядок). */
    fun newest(list: List<MiniAppManifest>): List<MiniAppManifest> = list

    /** Пагинация: limit элементов со смещением offset. */
    fun paginate(list: List<MiniAppManifest>, limit: Int, offset: Int): List<MiniAppManifest> {
        if (offset < 0) return emptyList()
        return list.subList(offset.coerceAtMost(list.size),
                (offset + limit).coerceAtMost(list.size))
    }

    fun fallback(): List<MiniAppManifest> = listOf(
        MiniAppManifest(
            id = "weather_app",
            title = "Погода",
            subtitle = "Город и температура",
            type = "web",
            url = "https://hydrachat.online/miniapps/weather/index.html",
            fullscreen = true,
            permissions = listOf("network"),
            featured = true,
            icon = "weather",
            photo = "",
            ratingAvg = -1.0,
            ratingCount = 0,
            users = 0,
            installs = 0,
            settings = listOf("city"),
            category = "utilities",
            tags = listOf("погода", "температура"),
            badges = emptyList(),
            screenshots = emptyList()
        ),
        MiniAppManifest(
            id = "currency_app",
            title = "Курс валют",
            subtitle = "Актуальный курс",
            type = "web",
            url = "https://hydrachat.online/miniapps/currency/index.html",
            fullscreen = true,
            permissions = listOf("network"),
            featured = true,
            icon = "currency",
            photo = "",
            ratingAvg = -1.0,
            ratingCount = 0,
            users = 0,
            installs = 0,
            settings = listOf("from", "to"),
            category = "finance",
            tags = listOf("валюта", "курс"),
            badges = emptyList(),
            screenshots = emptyList()
        ),
        MiniAppManifest(
            id = "xytor_vps",
            title = "VPS кабинет",
            subtitle = "Серверы, баланс, покупка",
            type = "web",
            url = "https://vps.cluster.h2onetwork.pro/",
            fullscreen = true,
            permissions = listOf("network"),
            featured = true,
            recommended = true,
            icon = "server",
            photo = "",
            ratingAvg = -1.0,
            ratingCount = 0,
            users = 0,
            installs = 0,
            settings = emptyList(),
            category = "infrastructure",
            tags = listOf("vps", "баланс"),
            badges = listOf("recommended"),
            screenshots = emptyList()
        ),
        MiniAppManifest(
            id = "botfather_app",
            title = "BotFather",
            subtitle = "Боты и публикация приложений",
            type = "web",
            url = "https://hydrachat.online/miniapps/botfather_app/index.html",
            fullscreen = true,
            permissions = listOf("network"),
            featured = true,
            icon = "botfather",
            photo = "",
            ratingAvg = -1.0,
            ratingCount = 0,
            users = 0,
            installs = 0,
            settings = emptyList(),
            category = "utilities",
            tags = listOf("боты", "публикация"),
            badges = emptyList(),
            screenshots = emptyList()
        ),
        MiniAppManifest(
            id = "vpn_indicator",
            title = "VPN-индикатор",
            subtitle = "Включён ли VPN на устройстве",
            type = "web",
            url = "https://hydrachat.online/miniapps/vpn/index.html",
            fullscreen = true,
            permissions = listOf("vpn_status"),
            featured = false,
            icon = "vpn",
            photo = "",
            ratingAvg = -1.0,
            ratingCount = 0,
            users = 0,
            installs = 0,
            settings = emptyList(),
            category = "utilities",
            tags = listOf("vpn", "безопасность", "сеть"),
            badges = emptyList(),
            screenshots = emptyList()
        )
    )
}
