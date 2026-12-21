package com.haligali.messenger.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
import com.haligali.messenger.miniapp.MiniAppRegistry

/**
 * Открывает мини-приложение как отдельный чат-экран:
 * есть шапка как у чата, но нет поля ввода сообщений.
 */
class MiniAppChatActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_miniapp_chat)

        val appId = intent.getStringExtra(EXTRA_APP_ID).orEmpty()
        val app = MiniAppRegistry.byId(appId)
        if (app == null) {
            finish()
            return
        }

        findViewById<android.widget.TextView>(R.id.title).text = app.title
        findViewById<android.widget.ImageButton>(R.id.back).setOnClickListener { finish() }

        val content = findViewById<android.widget.FrameLayout>(R.id.miniAppContent)
        content.addView(app.createView(this))
    }

    companion object {
        const val EXTRA_APP_ID = "mini_app_id"
    }
}
