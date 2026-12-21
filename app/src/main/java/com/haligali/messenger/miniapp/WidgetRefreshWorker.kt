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
        val city = ctx.getSharedPreferences("miniapp_widget_weather_app", Context.MODE_PRIVATE)
            .getString("data", null)?.let {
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
        val data = JSONObject()
        data.put("city", r.optString("name"))
        data.put("temp", temp)
        data.put("desc", "")
        ctx.getSharedPreferences("miniapp_widget_weather_app", Context.MODE_PRIVATE)
            .edit().putString("data", data.toString()).apply()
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
        val url = "https://api.frankfurter.app/latest?from=$from&to=$to"
        val j = JSONObject(URL(url).readText())
        val rate = j.getJSONObject("rates").getDouble(to)
        val data = JSONObject()
        data.put("from", from)
        data.put("to", to)
        data.put("rate", String.format("%.4f", rate))
        sp.edit().putString("data", data.toString()).apply()
    }
}
