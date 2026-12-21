package com.haligali.messenger.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haligali.messenger.miniapp.WeatherMiniApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Экран мини-приложения «Погода» на Jetpack Compose (remediation 2.2.5:
 * новые экраны — Compose вместо XML-разметки).
 */
class WeatherMiniAppActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WeatherTheme {
                WeatherScreen(
                    initialCity = WeatherMiniApp.savedCity(this),
                    initialTemp = WeatherMiniApp.savedTemp(this),
                    initialDesc = WeatherMiniApp.savedDesc(this),
                    onSaveCity = { city ->
                        WeatherMiniApp.saveCity(this, city)
                        Toast.makeText(this, "Город сохранён", Toast.LENGTH_SHORT).show()
                    },
                    onSaveWeather = { temp, desc ->
                        WeatherMiniApp.saveWeather(this, temp, desc)
                    },
                )
            }
        }
    }
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF20A56A),
    onPrimary = Color(0xFF07130D),
    background = Color(0xFFF7F7F8),
    onBackground = Color(0xFF111113),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF111113),
    onSurfaceVariant = Color(0xFF6E6F73),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF20A56A),
    onPrimary = Color(0xFF07130D),
    background = Color(0xFF111318),
    onBackground = Color(0xFFF2F2F4),
    surface = Color(0xFF1A1D24),
    onSurface = Color(0xFFF2F2F4),
    onSurfaceVariant = Color(0xFFA9ABB1),
)

@Composable
private fun WeatherTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}

@Composable
private fun WeatherScreen(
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
                val snap = withContext(Dispatchers.IO) {
                    WeatherMiniApp.fetchWeatherSync(city)
                }
                if (snap == null) {
                    description = "Город не найден"
                } else {
                    temperature = snap.temp
                    description = snap.desc
                    savedCity = snap.city
                    updated = "Обновлено: " +
                            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(20.dp),
    ) {
        Text(
            text = "Погода",
            color = MaterialTheme.colorScheme.onBackground,
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Мини-приложение Hydra",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 24.dp),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = cityInput,
                onValueChange = { cityInput = it },
                singleLine = true,
                label = { Text("Город") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    focusedTextColor = MaterialTheme.colorScheme.onSurface,
                    unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                    focusedLabelColor = MaterialTheme.colorScheme.primary,
                    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    cursorColor = MaterialTheme.colorScheme.primary,
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f),
            )
            Button(onClick = {
                val c = cityInput.trim()
                if (c.isEmpty()) {
                    Toast.makeText(context, "Введите город", Toast.LENGTH_SHORT).show()
                } else {
                    savedCity = c
                    onSaveCity(c)
                }
            }) {
                Text("Сохранить")
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(top = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = temperature,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 72.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 18.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = savedCity,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 4.dp),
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
                    .height(52.dp),
            ) {
                Text(if (loading) "Обновление…" else "Обновить погоду")
            }
            OutlinedButton(
                onClick = {
                    val a = context as? android.app.Activity
                    if (a != null) com.haligali.messenger.miniapp.MiniAppWidgets.addWidget(a, "weather_app")
                },
                modifier = Modifier.height(52.dp),
            ) {
                Text("Добавить к себе")
            }
        }
    }
}
