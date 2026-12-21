package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.widget.TextView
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.colorResource
import com.haligali.messenger.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Мини-приложение «Курс валют».
 * Сохраняет пару валют (from/to) и показывает текущий курс.
 * Данные берутся из открытого API без ключа (open.er-api.com).
 */
object CurrencyMiniApp : MiniApp {
    override val id: String = "currency_app"
    override val title: String = "Курс валют"
    override val subtitle: String = "Актуальный курс"

    // Разрешения мини-приложения (проверяются песочницей).
    override val permissions: List<String> = listOf("network")

    private const val PREFS = "miniapp_currency"
    private const val KEY_FROM = "from"
    private const val KEY_TO = "to"
    private const val KEY_RATE = "rate"
    private const val KEY_UPDATED = "updated"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun savedFrom(context: Context): String =
        prefs(context).getString(KEY_FROM, "USD") ?: "USD"

    fun savedTo(context: Context): String =
        prefs(context).getString(KEY_TO, "RUB") ?: "RUB"

    fun savePair(context: Context, from: String, to: String) {
        prefs(context).edit()
            .putString(KEY_FROM, from.trim().uppercase(Locale.ROOT))
            .putString(KEY_TO, to.trim().uppercase(Locale.ROOT))
            .apply()
    }

    fun savedRate(context: Context): String =
        prefs(context).getString(KEY_RATE, "—") ?: "—"

    fun savedUpdated(context: Context): String =
        prefs(context).getString(KEY_UPDATED, "") ?: ""

    fun saveRate(context: Context, rate: String, updated: String) {
        prefs(context).edit()
            .putString(KEY_RATE, rate)
            .putString(KEY_UPDATED, updated)
            .apply()
    }

    override fun createView(activity: Activity): View {
        val composeView = androidx.compose.ui.platform.ComposeView(activity)
        composeView.setContent {
            CurrencyTheme {
                CurrencyScreen(
                    initialFrom = savedFrom(activity),
                    initialTo = savedTo(activity),
                    initialRate = savedRate(activity),
                    initialUpdated = savedUpdated(activity),
                    onSavePair = { from, to -> savePair(activity, from, to) },
                    onSaveRate = { rate, updated -> saveRate(activity, rate, updated) },
                )
            }
        }
        return composeView
    }

    /** Загружает курс синхронно; вызывать из фонового потока. */
    fun fetchRateSync(from: String, to: String): Double? {
        val text = fetch("https://open.er-api.com/v6/latest/$from")
        val json = JSONObject(text)
        val rates = json.optJSONObject("rates") ?: return null
        val v = rates.optDouble(to, -1.0)
        return if (v > 0) v else null
    }

    /** Обновляет уже созданный виджет: сначала сохранённые данные, затем сеть. */
    override fun refreshWidget(context: Context, view: View) {
        fun find(tag: String): TextView? {
            return if (view.tag == tag) view as? TextView else findViewByTag(view, tag)
        }
        find("currency_pair")?.text = "${savedFrom(context)} → ${savedTo(context)}"
        find("currency_rate")?.text = savedRate(context)
        find("currency_updated")?.text = savedUpdated(context)

        if (!MiniAppRegistry.hasPermission(id, MiniAppPermission.NETWORK)) return
        val from = savedFrom(context)
        val to = savedTo(context)
        Thread {
            try {
                val rate = fetchRateSync(from, to) ?: return@Thread
                val rateStr = String.format(Locale.ROOT, "%.4f", rate)
                val upd = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                saveRate(context, rateStr, "Обновлено: $upd")
                (context as? Activity)?.runOnUiThread {
                    find("currency_pair")?.text = "$from → $to"
                    find("currency_rate")?.text = rateStr
                    find("currency_updated")?.text = "Обновлено: $upd"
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
        icon.text = "💱"
        icon.textSize = 16f
        header.addView(icon)
        val title = TextView(context)
        title.text = "  Курс валют"
        title.setTextColor(Color.parseColor("#CCFFFFFF"))
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        title.setTypeface(null, android.graphics.Typeface.BOLD)
        header.addView(title)
        root.addView(header)

        val pair = TextView(context)
        pair.tag = "currency_pair"
        pair.text = "${savedFrom(context)} → ${savedTo(context)}"
        pair.setTextColor(Color.parseColor("#E6FFFFFF"))
        pair.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        pair.setTypeface(null, android.graphics.Typeface.BOLD)
        val pairLp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        pairLp.topMargin = dp(context, 6)
        pair.layoutParams = pairLp
        root.addView(pair)

        val rate = TextView(context)
        rate.tag = "currency_rate"
        rate.text = savedRate(context)
        rate.setTextColor(Color.WHITE)
        rate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        rate.setTypeface(null, android.graphics.Typeface.BOLD)
        root.addView(rate)

        val updated = TextView(context)
        updated.tag = "currency_updated"
        updated.text = savedUpdated(context)
        updated.setTextColor(Color.parseColor("#AAFFFFFF"))
        updated.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        root.addView(updated)

        root.setOnClickListener {
            val a = context as? Activity
            if (a != null) open(a)
        }
        return root
    }

    private fun fetch(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.requestMethod = "GET"
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    private fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}

private val CurrencyLight = lightColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF20A56A),
    onPrimary = androidx.compose.ui.graphics.Color(0xFF07130D),
    background = androidx.compose.ui.graphics.Color(0xFFF7F7F8),
    onBackground = androidx.compose.ui.graphics.Color(0xFF111113),
    surface = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
    onSurface = androidx.compose.ui.graphics.Color(0xFF111113),
    onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFF6E6F73),
)

private val CurrencyDark = darkColorScheme(
    primary = androidx.compose.ui.graphics.Color(0xFF34D399),
    onPrimary = androidx.compose.ui.graphics.Color(0xFF07130D),
    background = androidx.compose.ui.graphics.Color(0xFF111318),
    onBackground = androidx.compose.ui.graphics.Color(0xFFF2F2F4),
    surface = androidx.compose.ui.graphics.Color(0xFF1A1D24),
    onSurface = androidx.compose.ui.graphics.Color(0xFFF2F2F4),
    onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFFA9ABB1),
)

@Composable
private fun CurrencyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) CurrencyDark else CurrencyLight,
        content = content,
    )
}

@Composable
fun CurrencyScreen(
    initialFrom: String,
    initialTo: String,
    initialRate: String,
    initialUpdated: String,
    onSavePair: (String, String) -> Unit,
    onSaveRate: (String, String) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var fromInput by remember { mutableStateOf(initialFrom) }
    var toInput by remember { mutableStateOf(initialTo) }
    var savedFrom by remember { mutableStateOf(initialFrom) }
    var savedTo by remember { mutableStateOf(initialTo) }
    var rate by remember { mutableStateOf(initialRate) }
    var updated by remember { mutableStateOf(initialUpdated) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun refresh() {
        if (loading) return
        val f = savedFrom
        val t = savedTo
        loading = true
        rate = "Загрузка..."
        scope.launch {
            try {
                val v = withContext(Dispatchers.IO) { CurrencyMiniApp.fetchRateSync(f, t) }
                if (v == null) {
                    rate = "Не найдено"
                } else {
                    val r = String.format(Locale.ROOT, "%.4f", v)
                    rate = r
                    val upd = "Обновлено: " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                    updated = upd
                    onSaveRate(r, upd)
                }
            } catch (t: Throwable) {
                rate = "Ошибка сети"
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
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = fromInput,
                        onValueChange = { fromInput = it },
                        singleLine = true,
                        label = { Text("Из") },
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
                    OutlinedTextField(
                        value = toInput,
                        onValueChange = { toInput = it },
                        singleLine = true,
                        label = { Text("В") },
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
                }
                Button(
                    onClick = {
                        val f = fromInput.trim().uppercase(Locale.ROOT)
                        val t = toInput.trim().uppercase(Locale.ROOT)
                        if (f.isEmpty() || t.isEmpty()) {
                            android.widget.Toast.makeText(context, "Введите валюты", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            savedFrom = f
                            savedTo = t
                            onSavePair(f, t)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Сохранить пару")
                }
            }
        }

        Spacer(Modifier.height(32.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "💱",
                fontSize = 64.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = rate,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = 64.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "${savedFrom} → ${savedTo}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 20.sp,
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
                Text(if (loading) "Обновление…" else "Обновить курс", fontSize = 16.sp)
            }
            OutlinedButton(
                onClick = {
                    val a = context as? Activity
                    if (a != null) MiniAppWidgets.addWidget(a, "currency_app")
                },
                modifier = Modifier.height(54.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text("Добавить к себе", fontSize = 14.sp)
            }
        }
    }
}