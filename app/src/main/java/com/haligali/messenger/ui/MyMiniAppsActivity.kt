package com.haligali.messenger.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
import com.haligali.messenger.miniapp.MiniApp
import com.haligali.messenger.miniapp.MiniAppRegistry
import com.haligali.messenger.miniapp.MiniAppWidgets
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

class MyMiniAppsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_my_mini_apps)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        // Быстро показываем кэш/фолбэк и потом обновляем с сервера.
        render()
        MiniAppRegistry.refreshCatalogForce(this) { runOnUiThread { render() } }
        // Серверная синхронизация установок (user_item): установленные с сервера
        // появляются в «Моих», локально добавленные не удаляются.
        syncInstalledWithServer()
        BottomIsland.attach(this, BottomIsland.TAB_BOTS)
    }

    override fun onResume() {
        super.onResume()
        try { BottomIsland.updateBadges(this) } catch (_: Throwable) {}
        render()
        syncInstalledWithServer()
    }

    private fun render() {
        val list = findViewById<ListView>(R.id.list)
        val empty = findViewById<TextView>(R.id.empty)
        val emptySubtitle = findViewById<TextView>(R.id.empty_subtitle)
        val apps = MiniAppRegistry.installedApps(this)

        if (apps.isEmpty()) {
            list.visibility = View.GONE
            empty.visibility = View.VISIBLE
            emptySubtitle.visibility = View.VISIBLE
        } else {
            list.visibility = View.VISIBLE
            empty.visibility = View.GONE
            emptySubtitle.visibility = View.GONE
            list.adapter = object : BaseAdapter() {
                override fun getCount() = apps.size
                override fun getItem(position: Int) = apps[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val app = apps[position]
                    val row = LinearLayout(this@MyMiniAppsActivity)
                    row.orientation = LinearLayout.VERTICAL
                    val pad = (12 * resources.displayMetrics.density).toInt()
                    row.setPadding(pad, pad, pad, pad)
                    row.setBackgroundResource(R.drawable.bg_glass_dialog)

                    val header = LinearLayout(this@MyMiniAppsActivity)
                    header.orientation = LinearLayout.HORIZONTAL
                    header.gravity = android.view.Gravity.CENTER_VERTICAL

                    val avatar = TextView(this@MyMiniAppsActivity)
                    avatar.text = app.title.take(1).uppercase()
                    avatar.setTextColor(0xFFFFFFFF.toInt())
                    avatar.gravity = android.view.Gravity.CENTER
                    avatar.textSize = 16f
                    avatar.setTypeface(null, android.graphics.Typeface.BOLD)
                    val avatarLp = LinearLayout.LayoutParams(48, 48)
                    avatarLp.setMargins(0, 0, 16, 0)
                    avatar.layoutParams = avatarLp
                    avatar.background = getDrawable(R.drawable.avatar_bg)
                    header.addView(avatar)

                    val title = TextView(this@MyMiniAppsActivity)
                    title.text = app.title
                    title.textSize = 16f
                    title.setTypeface(null, android.graphics.Typeface.BOLD)
                    title.setTextColor(getColor(R.color.text_primary))
                    header.addView(title)

                    row.addView(header)

                    val subtitle = TextView(this@MyMiniAppsActivity)
                    subtitle.text = app.subtitle
                    subtitle.textSize = 13f
                    subtitle.setTextColor(getColor(R.color.text_secondary))
                    subtitle.setPadding(0, 8, 0, 12)
                    row.addView(subtitle)

                    val actions = LinearLayout(this@MyMiniAppsActivity)
                    actions.orientation = LinearLayout.HORIZONTAL

                    val open = Button(this@MyMiniAppsActivity)
                    open.text = getString(R.string.my_mini_apps_open)
                    open.setBackgroundResource(R.drawable.bg_modal_button_primary)
                    open.setTextColor(getColor(R.color.hg_primary_text))
                    open.setPadding(24, 12, 24, 12)
                    open.setOnClickListener { app.open(this@MyMiniAppsActivity) }
                    actions.addView(open)

                    val widget = Button(this@MyMiniAppsActivity)
                    val visible = MiniAppWidgets.isWidgetVisible(this@MyMiniAppsActivity, app.id)
                    widget.text = if (visible) getString(R.string.miniapp_widgets_remove) else getString(R.string.miniapp_widgets_add)
                    widget.setBackgroundResource(R.drawable.bg_modal_button)
                    widget.setTextColor(getColor(R.color.text_primary))
                    widget.setPadding(24, 12, 24, 12)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.setMargins(12, 0, 0, 0)
                    widget.layoutParams = lp
                    widget.setOnClickListener {
                        if (MiniAppWidgets.isWidgetVisible(this@MyMiniAppsActivity, app.id)) {
                            MiniAppWidgets.removeWidget(this@MyMiniAppsActivity, app.id)
                            Toast.makeText(this@MyMiniAppsActivity, getString(R.string.miniapp_widget_removed), Toast.LENGTH_SHORT).show()
                        } else {
                            MiniAppWidgets.addWidget(this@MyMiniAppsActivity, app.id)
                        }
                        notifyDataSetChanged()
                    }
                    actions.addView(widget)
                    row.addView(actions)

                    return row
                }
            }
        }
    }

    /** GET /api/v1/catalog?installed=true: серверные установки пользователя -> локальные prefs, перерисовка. */
    private fun syncInstalledWithServer() {
        Thread {
            val toInstall = mutableListOf<String>()
            try {
                val userId = try {
                    com.haligali.messenger.XmppManager.get(applicationContext).ownBareJid()
                } catch (_: Throwable) { "" }
                val initData = if (userId.isNotEmpty()) {
                    "auth_date=${System.currentTimeMillis() / 1000}&chat=&query_id=${UUID.randomUUID()}&user=${URLEncoder.encode(userId, "UTF-8")}"
                } else ""
                val url = java.net.URL(
                    "https://hydrachat.online/api/v1/catalog?installed=true" +
                        (if (initData.isNotEmpty()) "&initData=" + URLEncoder.encode(initData, "UTF-8") else "")
                )
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 12000
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = org.json.JSONObject(text)
                    val arr = o.optJSONArray("items") ?: org.json.JSONArray()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optString("id")
                        if (id.isNotEmpty()) toInstall.add(id)
                    }
                }
            } catch (_: Throwable) {}
            // Слияние с локальным набором: сервер добавляет, никогда не удаляем локально.
            for (id in toInstall) {
                MiniAppRegistry.install(this@MyMiniAppsActivity, id)
            }
            runOnUiThread { render() }
        }.start()
    }
}
