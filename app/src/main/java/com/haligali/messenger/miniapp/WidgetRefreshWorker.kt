package com.haligali.messenger.miniapp

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONObject
import com.haligali.messenger.R
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class WidgetRefreshWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        try {
            refreshWeather(ctx)
        } catch (t: Throwable) {}
        try {
            refreshCurrency(ctx)
        } catch (t: Throwable) {}
        try {
            refreshBridge(ctx)
        } catch (t: Throwable) {}
        return Result.success()
    }

    /**
     * Обновляет виджет «Мосты» без открытия мини-приложения: запрашивает у панели
     * статус подключения Telegram и количество выбранных/синхронизированных чатов.
     * Авторизация — Basic XMPP (как в RoomTagsSync), пароль нигде не логируется.
     */
    private fun refreshBridge(ctx: Context) {
        val xm = com.haligali.messenger.XmppManager.get(ctx)
        val user = xm.ownLocalpart()
        val pw = xm.savedPassword()
        if (user.isNullOrEmpty() || pw.isNullOrEmpty()) return
        // Не тратим сеть, если виджет «Мосты» не добавлен на главный экран.
        val widgetPrefsName = "miniapp_widgets_$user"
        val visible = ctx.getSharedPreferences(widgetPrefsName, Context.MODE_PRIVATE)
            .getString("visible", "") ?: ""
        if (visible.split(',').map { it.trim() }.none { it == "bridge" }) return

        val endpoint = "https://panel.hydrachat.online/api/me/bridge/telegram/dialogs?limit=200"
        var conn: HttpURLConnection? = null
        try {
            conn = URL(endpoint).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.setRequestProperty("Accept", "application/json")
            val basic = android.util.Base64.encodeToString(
                "$user:$pw".toByteArray(StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP
            )
            conn.setRequestProperty("Authorization", "Basic $basic")
            val code = conn.responseCode
            val sp = ctx.getSharedPreferences("miniapp_widget_bridge", Context.MODE_PRIVATE)
            if (code == 404 || code == 400) {
                // Аккаунт Telegram не подключён.
                val data = JSONObject()
                data.put("status", "disconnected")
                data.put("selected", 0)
                data.put("synced", 0)
                data.put("chats", 0)
                data.put("updated_at", System.currentTimeMillis() / 1000)
                sp.edit().putString("data", data.toString()).apply()
                return
            }
            if (code !in 200..299) return
            val text = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { it.readText() }
            val root = JSONObject(text)
            val data = JSONObject()
            val connected = root.optString("status", "").lowercase() == "connected" || root.optBoolean("ok", false)
            data.put("status", if (connected) "connected" else "disconnected")
            val chats = root.optJSONArray("chats")
            var selected = 0
            var synced = 0
            if (chats != null) {
                for (i in 0 until chats.length()) {
                    val c = chats.optJSONObject(i) ?: continue
                    val isSynced = c.optBoolean("synced", false)
                    val isSelected = c.optBoolean("selected", false) || isSynced
                    if (isSelected) selected++
                    if (isSynced) synced++
                }
                data.put("chats", chats.length())
            }
            data.put("selected", selected)
            data.put("synced", synced)
            data.put("updated_at", System.currentTimeMillis() / 1000)
            sp.edit().putString("data", data.toString()).apply()
        } finally {
            try { conn?.disconnect() } catch (t: Throwable) {}
        }
    }

    private fun refreshWeather(ctx: Context) {
        val sp = ctx.getSharedPreferences("miniapp_widget_weather_app", Context.MODE_PRIVATE)
        val city = sp.getString("data", null)?.let {
            try { org.json.JSONObject(it).optString("city", "") } catch (t: Throwable) { "" }
        } ?: ""
        val q = if (city.isBlank()) ctx.getString(R.string.weather_default_city) else city
        val g = URL("https://geocoding-api.open-meteo.com/v1/search?name=" + java.net.URLEncoder.encode(q, "UTF-8") + "&count=1&language=ru&format=json").readText()
        val gj = JSONObject(g)
        val r = gj.optJSONArray("results")?.optJSONObject(0) ?: return
        val w = URL("https://api.open-meteo.com/v1/forecast?latitude=${r.getDouble("latitude")}&longitude=${r.getDouble("longitude")}&current_weather=true").readText()
        val wj = JSONObject(w)
        val cw = wj.getJSONObject("current_weather")
        val temp = Math.round(cw.getDouble("temperature")).toString() + "°C"
        val code = cw.optInt("weathercode", -1)
        val data = JSONObject()
        data.put("city", r.optString("name", q))
        data.put("temp", temp)
        data.put("code", code)
        data.put("desc", weatherDesc(ctx, code))
        sp.edit().putString("data", data.toString()).apply()
    }

    /** Короткое русское описание по коду Open-Meteo (для виджета). */
    private fun weatherDesc(ctx: Context, code: Int): String = when (code) {
        0 -> ctx.getString(R.string.weather_clear)
        1 -> ctx.getString(R.string.weather_mostly_clear)
        2 -> ctx.getString(R.string.weather_partly_cloudy)
        3 -> ctx.getString(R.string.weather_overcast)
        45, 48 -> ctx.getString(R.string.weather_fog)
        51, 53, 55 -> ctx.getString(R.string.weather_drizzle)
        56, 57 -> ctx.getString(R.string.weather_freezing_drizzle)
        61 -> ctx.getString(R.string.weather_slight_rain)
        63 -> ctx.getString(R.string.weather_rain)
        65 -> ctx.getString(R.string.weather_heavy_rain)
        66, 67 -> ctx.getString(R.string.weather_freezing_rain)
        71 -> ctx.getString(R.string.weather_slight_snow)
        73 -> ctx.getString(R.string.weather_snow)
        75 -> ctx.getString(R.string.weather_heavy_snow)
        77 -> ctx.getString(R.string.weather_snow_grains)
        80, 81, 82 -> ctx.getString(R.string.weather_showers)
        85, 86 -> ctx.getString(R.string.weather_snow_showers)
        95 -> ctx.getString(R.string.weather_thunder)
        96, 99 -> ctx.getString(R.string.weather_thunder_hail)
        else -> ""
    }

    private fun refreshCurrency(ctx: Context) {
        val sp = ctx.getSharedPreferences("miniapp_widget_currency_app", Context.MODE_PRIVATE)
        val raw = sp.getString("data", null)
        var from = "USD"; var to = "RUB"
        if (raw != null) {
            try {
                val o = JSONObject(raw)
                from = o.optString("from", from)
                to = o.optString("to", to)
            } catch (t: Throwable) {}
        }
        // open.er-api.com поддерживает RUB (в отличие от frankfurter.app).
        val j = JSONObject(URL("https://open.er-api.com/v6/latest/" + java.net.URLEncoder.encode(from, "UTF-8")).readText())
        val rate = j.getJSONObject("rates").getDouble(to)
        val pretty = if (rate >= 100) String.format("%.2f", rate) else String.format("%.4f", rate)
        val data = JSONObject()
        data.put("from", from)
        data.put("to", to)
        data.put("rate", "1 $from = $pretty $to")
        sp.edit().putString("data", data.toString()).apply()
    }
}
