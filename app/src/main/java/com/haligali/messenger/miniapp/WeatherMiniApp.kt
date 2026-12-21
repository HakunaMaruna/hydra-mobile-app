package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.haligali.messenger.R
import com.haligali.messenger.ui.WeatherMiniAppActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object WeatherMiniApp : MiniApp {
    override val id: String = "weather_app"
    override val title: String = "Погода"
    override val subtitle: String = "Город и температура"

    // Разрешения мини-приложения (проверяются песочницей).
    override val permissions: List<String> = listOf("network")

    private const val PREFS = "miniapp_weather"
    private const val KEY_CITY = "city"
    private const val KEY_TEMP = "temp"
    private const val KEY_DESC = "desc"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun savedCity(context: Context): String =
        prefs(context).getString(KEY_CITY, "Москва") ?: "Москва"

    fun saveCity(context: Context, city: String) {
        prefs(context).edit().putString(KEY_CITY, city.trim()).apply()
    }

    fun saveWeather(context: Context, temp: String, desc: String) {
        prefs(context).edit()
            .putString(KEY_TEMP, temp)
            .putString(KEY_DESC, desc)
            .apply()
    }

    fun savedTemp(context: Context): String =
        prefs(context).getString(KEY_TEMP, "—") ?: "—"

    fun savedDesc(context: Context): String =
        prefs(context).getString(KEY_DESC, "Обновите погоду") ?: "Обновите погоду"

    override fun createView(activity: Activity): View {
        val view = activity.layoutInflater.inflate(R.layout.activity_weather_miniapp, null)
        val cityInput = view.findViewById<EditText>(R.id.cityInput)
        val temperature = view.findViewById<TextView>(R.id.temperature)
        val description = view.findViewById<TextView>(R.id.description)
        val city = view.findViewById<TextView>(R.id.city)
        val updated = view.findViewById<TextView>(R.id.updated)

        val saved = savedCity(activity)
        cityInput.setText(saved)
        city.text = saved
        temperature.text = savedTemp(activity)
        description.text = savedDesc(activity)

        view.findViewById<Button>(R.id.saveCity).setOnClickListener {
            val c = cityInput.text.toString().trim()
            if (c.isEmpty()) {
                Toast.makeText(activity, "Введите город", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveCity(activity, c)
            city.text = c
            Toast.makeText(activity, "Город сохранён", Toast.LENGTH_SHORT).show()
        }

        val refresh = Runnable { refresh(activity, city, temperature, description, updated) }
        view.findViewById<Button>(R.id.refresh).setOnClickListener { refresh.run() }
        refresh.run()

        return view
    }

    /** Snapshot returned by the Open-Meteo lookup. */
    data class WeatherSnapshot(val city: String, val temp: String, val desc: String)

    /**
     * Blocking network lookup; call from a background thread/coroutine.
     * Returns null when the city was not found; throws on network/parse errors.
     */
    fun fetchWeatherSync(cityName: String): WeatherSnapshot? {
        val enc = URLEncoder.encode(cityName, "UTF-8")
        val geoText = fetch("https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=ru&format=json")
        val geo = JSONObject(geoText)
        val results = geo.optJSONArray("results")
        if (results == null || results.length() == 0) return null
        val first = results.getJSONObject(0)
        val lat = first.getDouble("latitude")
        val lon = first.getDouble("longitude")
        val name = first.optString("name", cityName)
        val forecastText = fetch("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true")
        val forecast = JSONObject(forecastText)
        val cw = forecast.getJSONObject("current_weather")
        val temp = cw.getDouble("temperature")
        val code = cw.getInt("weathercode")
        return WeatherSnapshot(name, "${temp.toInt()}°", weatherDescription(code))
    }

    private fun refresh(
        activity: Activity,
        city: TextView,
        temperature: TextView,
        description: TextView,
        updated: TextView
    ) {
        val c = savedCity(activity)
        city.text = c
        description.text = "Загрузка..."
        Thread {
            try {
                val snap = fetchWeatherSync(c)
                if (snap == null) {
                    activity.runOnUiThread { description.text = "Город не найден" }
                    return@Thread
                }
                saveWeather(activity, snap.temp, snap.desc)
                activity.runOnUiThread {
                    temperature.text = snap.temp
                    description.text = snap.desc
                    city.text = snap.city
                    updated.text = "Обновлено: ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())}"
                }
            } catch (t: Throwable) {
                activity.runOnUiThread { description.text = "Ошибка сети" }
            }
        }.start()
    }

    private fun fetch(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.requestMethod = "GET"
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun weatherDescription(code: Int): String = when (code) {
        0 -> "Ясно"
        1, 2, 3 -> "Облачно"
        45, 48 -> "Туман"
        51, 53, 55 -> "Морось"
        61, 63, 65 -> "Дождь"
        71, 73, 75 -> "Снег"
        80, 81, 82 -> "Ливень"
        95 -> "Гроза"
        else -> "Погода"
    }

    /** Обновляет уже созданный виджет: сначала сохранённые данные, затем сеть. */
    override fun refreshWidget(context: Context, view: View) {
        fun find(tag: String): TextView? {
            return if (view.tag == tag) view as? TextView else findViewByTag(view, tag)
        }
        // Сразу показываем сохранённые данные.
        find("weather_temp")?.text = savedTemp(context)
        find("weather_city")?.text = savedCity(context)
        find("weather_desc")?.text = savedDesc(context)

        // Сетевой refresh только при наличии разрешения network.
        if (!MiniAppRegistry.hasPermission(id, MiniAppPermission.NETWORK)) return
        val city = savedCity(context)
        Thread {
            try {
                val snap = fetchWeatherSync(city) ?: return@Thread
                saveWeather(context, snap.temp, snap.desc)
                (context as? android.app.Activity)?.runOnUiThread {
                    find("weather_temp")?.text = snap.temp
                    find("weather_city")?.text = snap.city
                    find("weather_desc")?.text = snap.desc
                } ?: run {
                    // Контекст не Activity — обновим при следующем populate.
                }
            } catch (t: Throwable) {
                // Оставляем сохранённые данные.
            }
        }.start()
    }

    private fun findViewByTag(root: View, tag: String): TextView? {
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                val r = findViewByTag(root.getChildAt(i), tag)
                if (r != null) return r
            }
        }
        return if (root.tag == tag && root is TextView) root else null
    }

    override fun createWidget(context: Context): View {
        val root = android.widget.LinearLayout(context)
        root.orientation = android.widget.LinearLayout.VERTICAL
        root.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        val bg = GradientDrawable()
        bg.cornerRadius = dp(context, 16).toFloat()
        bg.setColor(Color.parseColor("#88141824"))
        bg.setStroke(dp(context, 1), Color.parseColor("#44FFFFFF"))
        root.background = bg

        val title = TextView(context)
        title.text = "Погода"
        title.setTextColor(Color.WHITE)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        title.alpha = 0.8f
        root.addView(title)

        val temp = TextView(context)
        temp.tag = "weather_temp"
        temp.text = savedTemp(context)
        temp.setTextColor(Color.WHITE)
        temp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        temp.setTypeface(null, android.graphics.Typeface.BOLD)
        root.addView(temp)

        val city = TextView(context)
        city.tag = "weather_city"
        city.text = savedCity(context)
        city.setTextColor(Color.parseColor("#CCFFFFFF"))
        city.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        root.addView(city)

        val desc = TextView(context)
        desc.tag = "weather_desc"
        desc.text = savedDesc(context)
        desc.setTextColor(Color.parseColor("#AAFFFFFF"))
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        root.addView(desc)

        root.setOnClickListener {
            val a = context as? Activity
            if (a != null) open(a)
        }
        return root
    }

    private fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}
