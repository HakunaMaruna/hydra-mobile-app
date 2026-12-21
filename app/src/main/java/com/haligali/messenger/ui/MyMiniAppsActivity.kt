package com.haligali.messenger.ui

import android.content.Intent
import android.os.Bundle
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

        val list = findViewById<ListView>(R.id.list)
        val apps = MiniAppRegistry.apps.toList()
        list.adapter = object : BaseAdapter() {
            override fun getCount() = apps.size
            override fun getItem(position: Int) = apps[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val app = apps[position]
                val row = LinearLayout(this@MyMiniAppsActivity)
                row.orientation = LinearLayout.VERTICAL
                row.setPadding(24, 24, 24, 24)

                val title = TextView(this@MyMiniAppsActivity)
                title.text = app.title
                title.textSize = 16f
                title.setTypeface(null, android.graphics.Typeface.BOLD)
                row.addView(title)

                val subtitle = TextView(this@MyMiniAppsActivity)
                subtitle.text = app.subtitle
                subtitle.textSize = 13f
                row.addView(subtitle)

                val actions = LinearLayout(this@MyMiniAppsActivity)
                actions.orientation = LinearLayout.HORIZONTAL

                val open = Button(this@MyMiniAppsActivity)
                open.text = "Открыть"
                open.setOnClickListener { app.open(this@MyMiniAppsActivity) }
                actions.addView(open)

                val widget = Button(this@MyMiniAppsActivity)
                val visible = MiniAppWidgets.isWidgetVisible(this@MyMiniAppsActivity, app.id)
                widget.text = if (visible) "Убрать виджет" else "Добавить виджет"
                widget.setOnClickListener {
                    if (MiniAppWidgets.isWidgetVisible(this@MyMiniAppsActivity, app.id)) {
                        MiniAppWidgets.removeWidget(this@MyMiniAppsActivity, app.id)
                        Toast.makeText(this@MyMiniAppsActivity, "Виджет убран", Toast.LENGTH_SHORT).show()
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