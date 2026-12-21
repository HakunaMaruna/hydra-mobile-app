package com.haligali.messenger.miniapp

import android.content.Context
import android.content.Intent
import android.view.View
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.haligali.messenger.ui.WeatherMiniAppActivity

object WeatherMiniApp : MiniApp {
    override val id: String = "weather"
    override val title: String = "Погода"
    override val subtitle: String = "Город и температура"

    private const val PREFS = "miniapp_weather"
    private const val KEY_CITY = "city"
    private const val KEY_TEMP = "temp"
    private const val KEY_DESC = "desc"
    private const val KEY_UPDATED = "updated"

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
            .putLong(KEY_UPDATED, System.currentTimeMillis())
            .apply()
    }

    fun savedTemp(context: Context): String =
        prefs(context).getString(KEY_TEMP, "—") ?: "—"

    fun savedDesc(context: Context): String =
        prefs(context).getString(KEY_DESC, "Обновите погоду") ?: "Обновите погоду"

    override fun open(context: Context) {
        val i = Intent(context, WeatherMiniAppActivity::class.java)
        if (context !is android.app.Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
    }

    override fun createWidget(context: Context): View {
        val root = LinearLayout(context)
        root.orientation = LinearLayout.VERTICAL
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
        temp.text = savedTemp(context)
        temp.setTextColor(Color.WHITE)
        temp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        temp.setTypeface(null, android.graphics.Typeface.BOLD)
        root.addView(temp)

        val city = TextView(context)
        city.text = savedCity(context)
        city.setTextColor(Color.parseColor("#CCFFFFFF"))
        city.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        root.addView(city)

        val desc = TextView(context)
        desc.text = savedDesc(context)
        desc.setTextColor(Color.parseColor("#AAFFFFFF"))
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        root.addView(desc)

        root.setOnClickListener { open(context) }
        return root
    }

    private fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}
