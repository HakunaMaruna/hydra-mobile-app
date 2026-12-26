package com.haligali.messenger.miniapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Каталог мини-приложений. Источник — только серверный API /api/v1/catalog
 * (type=miniapp). В APK нет встроенного списка приложений и landing-фолбэков:
 * если API недоступен, используется последний успешный кэш (или пустой список).
 */
object MiniAppCatalog {
    const val CATALOG_URL = "https://hydrachat.online/api/v1/catalog?type=miniapp&limit=100"
    private const val PREFS = "miniapp_catalog"
    private const val KEY_JSON = "json"
    private const val KEY_TS = "ts"
    private const val TTL_MS = 5 * 60 * 1000L

    fun loadCached(context: Context): List<MiniAppManifest>? = loadCached(context, allowStale = false)

    fun loadCached(context: Context, allowStale: Boolean): List<MiniAppManifest>? {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = sp.getString(KEY_JSON, null) ?: return null
        val ts = sp.getLong(KEY_TS, 0L)
        if (!allowStale && System.currentTimeMillis() - ts > TTL_MS) return null
        return parse(json)
    }

    fun saveCached(context: Context, json: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, json)
            .putLong(KEY_TS, System.currentTimeMillis())
            .apply()
    }

    /** Парсит ответ /api/v1/catalog (items) или старый {apps:[...]} без хардкода. */
    fun parse(text: String?): List<MiniAppManifest> {
        if (text.isNullOrBlank()) return emptyList()
        return try {
            val root = JSONObject(text)
            val arr = root.optJSONArray("items") ?: root.optJSONArray("apps") ?: JSONArray()
            val out = mutableListOf<MiniAppManifest>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                if (id.isEmpty()) continue
                val rawType = o.optString("type", "miniapp").trim().lowercase()
                // Виджеты — отдельная сущность /api/v1/widgets, не мини-приложения.
                if (rawType == "widget" || rawType == "bot") continue
                val perms = mutableListOf<String>()
                val pa = o.optJSONArray("permissions")
                if (pa != null) for (j in 0 until pa.length()) perms.add(pa.optString(j))
                val stats = o.optJSONObject("stats")
                val settings = mutableListOf<String>()
                val sa = o.optJSONArray("settings")
                if (sa != null) for (j in 0 until sa.length()) settings.add(sa.optString(j))
                out.add(
                    MiniAppManifest(
                        id = id,
                        title = o.optString("title", id),
                        subtitle = o.optString("subtitle", ""),
                        description = o.optString("description", ""),
                        version = o.optString("version", "1.0"),
                        type = if (rawType == "miniapp" || rawType.isEmpty()) "web" else rawType,
                        url = o.optString("url", ""),
                        permissions = perms,
                        featured = o.optBoolean("featured", false) || o.optBoolean("is_featured", false),
                        recommended = o.optBoolean("recommended", false) || o.optBoolean("is_recommended", false),
                        icon = o.optString("icon", ""),
                        photo = o.optString("photo", ""),
                        ratingAvg = when {
                            o.has("ratingAvg") && !o.isNull("ratingAvg") -> o.optDouble("ratingAvg", -1.0)
                            stats != null && stats.has("rating_avg") && !stats.isNull("rating_avg") -> stats.optDouble("rating_avg", -1.0)
                            stats != null && stats.has("ratingAvg") && !stats.isNull("ratingAvg") -> stats.optDouble("ratingAvg", -1.0)
                            else -> -1.0
                        },
                        ratingCount = if (o.has("ratingCount")) o.optInt("ratingCount", 0)
                            else stats?.optInt("rating_count", 0) ?: stats?.optInt("ratingCount", 0) ?: 0,
                        commentsCount = if (o.has("commentsCount")) o.optInt("commentsCount", 0)
                            else stats?.optInt("comments_count", 0) ?: stats?.optInt("commentsCount", 0) ?: 0,
                        users = if (o.has("users")) o.optInt("users", 0)
                            else stats?.optInt("users_count", 0) ?: stats?.optInt("users", 0) ?: 0,
                        installs = if (o.has("installs")) o.optInt("installs", 0)
                            else stats?.optInt("installs_count", 0) ?: stats?.optInt("installs", 0) ?: 0,
                        settings = settings,
                        fullscreen = o.optBoolean("fullscreen", true),
                        category = o.optString("category", ""),
                        tags = jsonTags(o.optJSONArray("tags")),
                        badges = jsonTags(o.optJSONArray("badges")),
                        screenshots = jsonTags(o.optJSONArray("screenshots"))
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun fetch(): List<MiniAppManifest> {
        return try {
            val conn = java.net.URL(CATALOG_URL).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "HydraApp/1.0")
            if (conn.responseCode !in 200..299) return emptyList()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            parse(text)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun fetch(context: Context): List<MiniAppManifest> = fetch(context, force = false)

    fun fetchForce(context: Context): List<MiniAppManifest> = fetch(context, force = true)

    private fun fetch(context: Context, force: Boolean): List<MiniAppManifest> {
        if (!force) loadCached(context)?.let { return it }
        return try {
            val res = CatalogApi.fetchMiniAppsRawSync(context.applicationContext)
            if (res.code !in 200..299) return loadCached(context, allowStale = true) ?: emptyList()
            saveCached(context, res.body)
            parse(res.body)
        } catch (_: Exception) {
            loadCached(context, allowStale = true) ?: emptyList()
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

    fun recommended(list: List<MiniAppManifest>): List<MiniAppManifest> =
        list.filter { it.recommended || "recommended" in it.badges }

    fun byCategory(list: List<MiniAppManifest>, category: String): List<MiniAppManifest> {
        if (category.isBlank()) return list
        return list.filter { it.category.equals(category, ignoreCase = true) }
    }

    fun popular(list: List<MiniAppManifest>): List<MiniAppManifest> = list.sortedByDescending { it.installs }

    fun newest(list: List<MiniAppManifest>): List<MiniAppManifest> = list

    fun paginate(list: List<MiniAppManifest>, limit: Int, offset: Int): List<MiniAppManifest> {
        if (offset < 0) return emptyList()
        return list.subList(offset.coerceAtMost(list.size), (offset + limit).coerceAtMost(list.size))
    }

    /** Встроенных приложений нет — только данные API. */
    fun fallback(): List<MiniAppManifest> = emptyList()
}
