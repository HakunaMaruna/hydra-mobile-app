package com.haligali.messenger.ui

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.util.ThemePrefs

/**
 * Общая база для всех экранов, чтобы настройка «Размер шрифта» масштабировала весь
 * интерфейс, а не только текст сообщений.
 *
 * `Configuration.fontScale` применяется обёрткой базового контекста здесь, а не правкой
 * ресурсов Application: AppCompat пересобирает конфигурацию активности из системной, и
 * изменение на уровне Application было бы отброшено до первого `onCreate`. Обёртка
 * сохраняет масштаб для всех `sp`, которые инфлейтит экран.
 */
open class BaseActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemePrefs.wrapForFontScale(newBase))
    }
}
