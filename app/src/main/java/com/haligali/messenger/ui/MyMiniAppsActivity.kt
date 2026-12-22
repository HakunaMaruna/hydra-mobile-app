package com.haligali.messenger.ui

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
import com.haligali.messenger.miniapp.MiniApp
import com.haligali.messenger.miniapp.MiniAppRegistry
import com.haligali.messenger.miniapp.MiniAppWidgets

class MyMiniAppsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_my_mini_apps)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.emptyCatalogBtn).setOnClickListener {
            // Пустое состояние ведёт в каталог ботов/mini-apps.
            startActivity(Intent(this, BotsActivity::class.java))
        }
        // Быстро показываем кэш/фолбэк и потом обновляем с сервера.
        render()
        MiniAppRegistry.refreshCatalogForce(this) { runOnUiThread { render() } }
        BottomIsland.attach(this, BottomIsland.TAB_BOTS)
    }

    override fun onResume() {
        super.onResume()
        try { BottomIsland.updateBadges(this) } catch (_: Throwable) {}
        // Возврат из каталога может изменить список установленных приложений.
        render()
    }

    private fun render() {
        val list = findViewById<ListView>(R.id.list)
        val empty = findViewById<View>(R.id.emptyState)
        val subtitle = findViewById<TextView>(R.id.subtitle)
        val apps = MiniAppRegistry.installedApps(this)

        subtitle.text = if (apps.isEmpty()) {
            getString(R.string.my_mini_apps_subtitle)
        } else {
            getString(R.string.my_mini_apps_count, apps.size)
        }

        if (apps.isEmpty()) {
            list.visibility = View.GONE
            empty.visibility = View.VISIBLE
        } else {
            list.visibility = View.VISIBLE
            empty.visibility = View.GONE
            list.adapter = object : BaseAdapter() {
                override fun getCount() = apps.size
                override fun getItem(position: Int) = apps[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val app = apps[position]
                    val row = LinearLayout(this@MyMiniAppsActivity)
                    row.orientation = LinearLayout.VERTICAL
                    val pad = dp(14)
                    row.setPadding(pad, pad, pad, pad)
                    row.setBackgroundResource(R.drawable.bg_glass_card)
                    row.isClickable = true
                    row.isFocusable = true
                    row.contentDescription = getString(R.string.my_mini_apps_open) + ": " + app.title

                    val header = LinearLayout(this@MyMiniAppsActivity)
                    header.orientation = LinearLayout.HORIZONTAL
                    header.gravity = Gravity.CENTER_VERTICAL

                    val avatar = TextView(this@MyMiniAppsActivity)
                    avatar.text = app.title.take(1).uppercase()
                    avatar.setTextColor(0xFFFFFFFF.toInt())
                    avatar.gravity = Gravity.CENTER
                    avatar.textSize = 16f
                    avatar.setTypeface(null, android.graphics.Typeface.BOLD)
                    val avatarLp = LinearLayout.LayoutParams(dp(48), dp(48))
                    avatarLp.setMargins(0, 0, dp(14), 0)
                    avatar.layoutParams = avatarLp
                    avatar.background = getDrawable(R.drawable.avatar_bg)
                    header.addView(avatar)

                    val textCol = LinearLayout(this@MyMiniAppsActivity)
                    textCol.orientation = LinearLayout.VERTICAL
                    textCol.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

                    val title = TextView(this@MyMiniAppsActivity)
                    title.text = app.title
                    title.textSize = 16f
                    title.setTypeface(null, android.graphics.Typeface.BOLD)
                    title.setTextColor(getColor(R.color.text_primary))
                    textCol.addView(title)

                    val meta = TextView(this@MyMiniAppsActivity)
                    val widgetVisible = MiniAppWidgets.isWidgetVisible(this@MyMiniAppsActivity, app.id)
                    meta.text = if (widgetVisible) getString(R.string.my_mini_apps_widget_on) else getString(R.string.my_mini_apps_widget_off)
                    meta.textSize = 12f
                    meta.setTextColor(getColor(R.color.text_secondary))
                    val metaLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    metaLp.topMargin = dp(2)
                    meta.layoutParams = metaLp
                    textCol.addView(meta)

                    header.addView(textCol)
                    row.addView(header)

                    val subtitleView = TextView(this@MyMiniAppsActivity)
                    subtitleView.text = app.subtitle
                    subtitleView.textSize = 13f
                    subtitleView.setTextColor(getColor(R.color.text_secondary))
                    subtitleView.setPadding(0, dp(8), 0, dp(14))
                    row.addView(subtitleView)

                    val actions = LinearLayout(this@MyMiniAppsActivity)
                    actions.orientation = LinearLayout.HORIZONTAL

                    val open = Button(this@MyMiniAppsActivity)
                    open.text = getString(R.string.my_mini_apps_open)
                    open.minHeight = dp(48)
                    open.setBackgroundResource(R.drawable.bg_modal_button_primary)
                    open.setTextColor(getColor(R.color.hg_primary_text))
                    open.setPadding(dp(20), dp(10), dp(20), dp(10))
                    open.setOnClickListener { app.open(this@MyMiniAppsActivity) }
                    actions.addView(open)

                    val widget = Button(this@MyMiniAppsActivity)
                    val visible = MiniAppWidgets.isWidgetVisible(this@MyMiniAppsActivity, app.id)
                    widget.text = if (visible) getString(R.string.miniapp_widgets_remove) else getString(R.string.miniapp_widgets_add)
                    widget.minHeight = dp(48)
                    widget.setBackgroundResource(R.drawable.bg_modal_button)
                    widget.setTextColor(getColor(R.color.text_primary))
                    widget.setPadding(dp(20), dp(10), dp(20), dp(10))
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.setMargins(dp(10), 0, 0, 0)
                    widget.layoutParams = lp
                    widget.contentDescription = widget.text.toString() + ": " + app.title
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

                    row.setOnClickListener { app.open(this@MyMiniAppsActivity) }
                    return row
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
