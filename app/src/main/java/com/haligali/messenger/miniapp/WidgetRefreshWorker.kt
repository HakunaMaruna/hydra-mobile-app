package com.haligali.messenger.miniapp

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.net.URL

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
        return Result.success()
    }

    private fun refreshWeather(ctx: Context) {
        val sp = ctx.getSharedPreferences("miniapp_widget_weather_app", Context.MODE_PRIVATE)
        val city = sp.getString("data", null)?.let {
            try { org.json.JSONObject(it).optString("city", "") } catch (t: Throwable) { "" }
        } ?: ""
        val q = if (city.isBlank()) "Москва" else city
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
        data.put("desc", weatherDesc(code))
        sp.edit().putString("data", data.toString()).apply()
    }

    /** Короткое русское описание по коду Open-Meteo (для виджета). */
    private fun weatherDesc(code: Int): String = when (code) {
        0 -> "Ясно"
        1 -> "Преимущественно ясно"
        2 -> "Переменная облачность"
        3 -> "Пасмурно"
        45, 48 -> "Туман"
        51, 53, 55 -> "Морось"
        56, 57 -> "Ледяная морось"
        61 -> "Небольшой дождь"
        63 -> "Дождь"
        65 -> "Сильный дождь"
        66, 67 -> "Ледяной дождь"
        71 -> "Небольшой снег"
        73 -> "Снег"
        75 -> "Сильный снег"
        77 -> "Снежная крупа"
        80, 81, 82 -> "Ливень"
        85, 86 -> "Снегопад"
        95 -> "Гроза"
        96, 99 -> "Гроза с градом"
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
