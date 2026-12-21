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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.res.colorResource
import com.haligali.messenger.R
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
        val composeView = androidx.compose.ui.platform.ComposeView(activity)
        composeView.setContent {
            WeatherTheme {
                WeatherScreen(
                    initialCity = savedCity(activity),
                    initialTemp = savedTemp(activity),
                    initialDesc = savedDesc(activity),
                    onSaveCity = { city ->
                        saveCity(activity, city)
                        android.widget.Toast.makeText(activity, "Город сохранён", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    onSaveWeather = { temp, desc -> saveWeather(activity, temp, desc) },
                )
            }
        }
        return composeView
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
        find("weather_icon")?.text = weatherIcon(savedDesc(context))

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
                    find("weather_icon")?.text = weatherIcon(snap.desc)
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
        root.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        val bg = GradientDrawable()
        bg.cornerRadius = dp(context, 18).toFloat()
        bg.setColor(Color.parseColor("#B3141824"))
        bg.setStroke(dp(context, 1), Color.parseColor("#55FFFFFF"))
        root.background = bg
        root.elevation = dp(context, 4).toFloat()

        val header = android.widget.LinearLayout(context)
        header.orientation = android.widget.LinearLayout.HORIZONTAL
        header.gravity = android.view.Gravity.CENTER_VERTICAL
        val icon = TextView(context)
        icon.tag = "weather_icon"
        icon.text = weatherIcon(savedDesc(context))
        icon.textSize = 16f
        header.addView(icon)
        val title = TextView(context)
        title.text = "  Погода"
        title.setTextColor(Color.parseColor("#CCFFFFFF"))
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        title.setTypeface(null, android.graphics.Typeface.BOLD)
        header.addView(title)
        root.addView(header)

        val temp = TextView(context)
        temp.tag = "weather_temp"
        temp.text = savedTemp(context)
        temp.setTextColor(Color.WHITE)
        temp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
        temp.setTypeface(null, android.graphics.Typeface.BOLD)
        val tempLp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        tempLp.topMargin = dp(context, 6)
        temp.layoutParams = tempLp
        root.addView(temp)

        val city = TextView(context)
        city.tag = "weather_city"
        city.text = savedCity(context)
        city.setTextColor(Color.parseColor("#E6FFFFFF"))
        city.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        city.setTypeface(null, android.graphics.Typeface.BOLD)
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

    fun weatherIcon(desc: String): String = when {
        desc.contains("Ясно") -> "\u2600\uFE0F"
        desc.contains("Облачно") -> "\u2601\uFE0F"
        desc.contains("Туман") -> "\uD83C\uDF2B\uFE0F"
        desc.contains("Морось") -> "\uD83C\uDF26\uFE0F"
        desc.contains("Ливень") -> "\u26C8\uFE0F"
        desc.contains("Дождь") -> "\uD83C\uDF27\uFE0F"
        desc.contains("Снег") -> "\uD83C\uDF28\uFE0F"
        desc.contains("Гроза") -> "\u26A1"
        else -> "\uD83C\uDF24\uFE0F"
    }

    private fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}

private val WeatherLight = lightColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF20A56A),
    onPrimary = androidx.compose.ui.graphics.Color(0xFF07130D),
    background = androidx.compose.ui.graphics.Color(0xFFF7F7F8),
    onBackground = androidx.compose.ui.graphics.Color(0xFF111113),
    surface = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
    onSurface = androidx.compose.ui.graphics.Color(0xFF111113),
    onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFF6E6F73),
)

private val WeatherDark = darkColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF34D399),
    onPrimary = androidx.compose.ui.graphics.Color(0xFF07130D),
    background = androidx.compose.ui.graphics.Color(0xFF111318),
    onBackground = androidx.compose.ui.graphics.Color(0xFFF2F2F4),
    surface = androidx.compose.ui.graphics.Color(0xFF1A1D24),
    onSurface = androidx.compose.ui.graphics.Color(0xFFF2F2F4),
    onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFFA9ABB1),
)

@Composable
private fun WeatherTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) WeatherDark else WeatherLight,
        content = content,
    )
}

@Composable
fun WeatherScreen(
    initialCity: String,
    initialTemp: String,
    initialDesc: String,
    onSaveCity: (String) -> Unit,
    onSaveWeather: (String, String) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var cityInput by remember { mutableStateOf(initialCity) }
    var savedCity by remember { mutableStateOf(initialCity) }
    var temperature by remember { mutableStateOf(initialTemp) }
    var description by remember { mutableStateOf(initialDesc) }
    var updated by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun refresh() {
        if (loading) return
        val city = savedCity
        loading = true
        description = "Загрузка..."
        scope.launch {
            try {
                val snap = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    WeatherMiniApp.fetchWeatherSync(city)
                }
                if (snap == null) {
                    description = "Город не найден"
                } else {
                    temperature = snap.temp
                    description = snap.desc
                    savedCity = snap.city
                    updated = "Обновлено: " +
                            java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
                    onSaveWeather(snap.temp, snap.desc)
                }
            } catch (t: Throwable) {
                description = "Ошибка сети"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val gradient = Brush.verticalGradient(
        colors = listOf(androidx.compose.ui.graphics.Color(0xFF1A1D24), androidx.compose.ui.graphics.Color(0xFF0F1116)),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(gradient)
            .padding(20.dp),
    ) {
        // City input card.
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = cityInput,
                    onValueChange = { cityInput = it },
                    singleLine = true,
                    label = { Text("Город") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colorResource(R.color.hg_primary),
                        unfocusedBorderColor = colorResource(R.color.hg_outline),
                        focusedTextColor = colorResource(R.color.hg_text),
                        unfocusedTextColor = colorResource(R.color.hg_text),
                        focusedLabelColor = colorResource(R.color.hg_primary),
                        unfocusedLabelColor = colorResource(R.color.hg_text_2),
                        cursorColor = colorResource(R.color.hg_primary),
                        focusedContainerColor = colorResource(R.color.hg_surface),
                        unfocusedContainerColor = colorResource(R.color.hg_surface),
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val c = cityInput.trim()
                        if (c.isEmpty()) {
                            android.widget.Toast.makeText(context, "Введите город", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            savedCity = c
                            onSaveCity(c)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                ) {
                    Text("Сохранить")
                }
            }
        }

        Spacer(Modifier.height(32.dp))

        // Weather hero.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = WeatherMiniApp.weatherIcon(description),
                fontSize = 64.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = temperature,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 88.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 20.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                text = savedCity,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 8.dp),
            )
            if (updated.isNotEmpty()) {
                Text(
                    text = updated,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { refresh() },
                enabled = !loading,
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(if (loading) "Обновление…" else "Обновить погоду", fontSize = 16.sp)
            }
            OutlinedButton(
                onClick = {
                    val a = context as? android.app.Activity
                    if (a != null) MiniAppWidgets.addWidget(a, "weather_app")
                },
                modifier = Modifier.height(54.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text("Добавить к себе", fontSize = 14.sp)
            }
        }
    }
}
