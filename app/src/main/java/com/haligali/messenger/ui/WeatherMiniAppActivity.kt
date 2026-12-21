package com.haligali.messenger.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
import com.haligali.messenger.miniapp.WeatherMiniApp
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class WeatherMiniAppActivity : AppCompatActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var cityInput: EditText
    private lateinit var temperature: TextView
    private lateinit var description: TextView
    private lateinit var city: TextView
    private lateinit var updated: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_weather_miniapp)

        cityInput = findViewById(R.id.cityInput)
        temperature = findViewById(R.id.temperature)
        description = findViewById(R.id.description)
        city = findViewById(R.id.city)
        updated = findViewById(R.id.updated)

        val saved = WeatherMiniApp.savedCity(this)
        cityInput.setText(saved)
        city.text = saved
        temperature.text = WeatherMiniApp.savedTemp(this)
        description.text = WeatherMiniApp.savedDesc(this)

        findViewById<Button>(R.id.saveCity).setOnClickListener {
            val c = cityInput.text.toString().trim()
            if (c.isEmpty()) {
                Toast.makeText(this, "Введите город", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            WeatherMiniApp.saveCity(this, c)
            city.text = c
            Toast.makeText(this, "Город сохранён", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.refresh).setOnClickListener {
            refresh()
        }

        refresh()
    }

    private fun refresh() {
        val c = WeatherMiniApp.savedCity(this)
        city.text = c
        description.text = "Загрузка..."
        Thread {
            try {
                val enc = URLEncoder.encode(c, "UTF-8")
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=ru&format=json"
                val geoText = fetch(geoUrl)
                val geo = JSONObject(geoText)
                val results = geo.optJSONArray("results")
                if (results == null || results.length() == 0) {
                    ui.post { description.text = "Город не найден" }
                    return@Thread
                }
                val first = results.getJSONObject(0)
                val lat = first.getDouble("latitude")
                val lon = first.getDouble("longitude")
                val name = first.optString("name", c)
                val forecastUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true"
                val forecastText = fetch(forecastUrl)
                val forecast = JSONObject(forecastText)
                val cw = forecast.getJSONObject("current_weather")
                val temp = cw.getDouble("temperature")
                val code = cw.getInt("weathercode")
                val desc = weatherDescription(code)
                WeatherMiniApp.saveWeather(this, "${temp.toInt()}°", desc)
                ui.post {
                    temperature.text = "${temp.toInt()}°"
                    description.text = desc
                    city.text = name
                    updated.text = "Обновлено: ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())}"
                }
            } catch (t: Throwable) {
                ui.post { description.text = "Ошибка сети" }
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
}
