package com.haligali.messenger.miniapp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Каталог мини-приложений.
 * Сетевой запрос выполняется в фоне; при ошибке используется встроенный список.
 */
object MiniAppCatalog {
    const val CATALOG_URL = "https://hydrachat.online/miniapps/catalog.json"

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
                out.add(
                    MiniAppManifest(
                        id = id,
                        title = o.optString("title", id),
                        subtitle = o.optString("subtitle", ""),
                        version = o.optString("version", "1.0"),
                        permissions = perms,
                        featured = o.optBoolean("featured", false)
                    )
                )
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
            if (conn.responseCode !in 200..299) return fallback()
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            parse(text)
        } catch (t: Throwable) {
            fallback()
        }
    }

    fun fallback(): List<MiniAppManifest> = listOf(
        MiniAppManifest(
            id = "weather_app",
            title = "Погода",
            subtitle = "Город и температура",
            permissions = listOf("network"),
            featured = true
        )
    )
}
