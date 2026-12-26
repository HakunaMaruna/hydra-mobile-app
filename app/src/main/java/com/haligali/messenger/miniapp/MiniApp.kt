package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import com.haligali.messenger.ui.MiniAppChatActivity

interface MiniApp {
    val id: String
    val title: String
    val subtitle: String

    // Разрешения, которые нужны мини-приложению (например, network).
    val permissions: List<String> get() = emptyList()

    // Картинка приложения для карточки свёрнутого окна: логотип/фото из каталога.
    // Пустая строка — картинки нет, покажем букву или живой превью-снимок.
    val artworkUrl: String get() = ""

    fun open(activity: Activity) {
        // Открываем мини-приложение внутри текущего экрана (overlay),
        // а не отдельной Activity — как в Telegram Mini Apps.
        MiniAppHost.show(activity, this)
    }

    fun open(context: Context) {
        val a = context as? Activity
        if (a != null) {
            open(a)
        } else {
            // Fallback для контекста без Activity.
            val i = Intent(context, MiniAppChatActivity::class.java)
            i.putExtra(MiniAppChatActivity.EXTRA_APP_ID, id)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
    }

    fun createView(activity: Activity): View
}
