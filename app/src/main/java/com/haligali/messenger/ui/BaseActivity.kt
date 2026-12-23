package com.haligali.messenger.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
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

    /**
     * P2-4: AMOLED применяется как theme overlay до инфлейта layout'ов, поэтому
     * `?attr/hgColor*` в разметке и drawable сразу получают чёрные поверхности
     * (без ручной перекраски каждого экрана). Текст/акценты остаются из night-темы.
     */
    override fun onApplyThemeResource(theme: android.content.res.Resources.Theme, resid: Int, first: Boolean) {
        super.onApplyThemeResource(theme, resid, first)
        if (ThemePrefs.isAmoled(this)) {
            try {
                theme.applyStyle(R.style.ThemeOverlay_HG_Amoled, true)
            } catch (_: Throwable) {
                // Fallback: applyAmoledBlack() in onCreate still paints the window.
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyAmoledBlack()
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        applyAmoledBlack()
    }

    /**
     * AMOLED (P2-4): чистый чёрный фон/системные панели поверх тёмной темы.
     * Корневой контент и window background перекрашиваются в #000000; карточки
     * (`@color/surface`) остаются тёмно-серыми — получается AMOLED-контраст.
     */
    protected fun applyAmoledBlack() {
        if (!ThemePrefs.isAmoled(this)) return
        val black = Color.BLACK
        window?.decorView?.setBackgroundColor(black)
        window?.statusBarColor = black
        window?.navigationBarColor = black
        val content = findViewById<View>(android.R.id.content)
        content?.setBackgroundColor(black)
        // Many screens set @color/screen_bg on their root layout; recolor the first
        // content child too so the black is visible without a full color refactor.
        // Skip chat roots: wallpaper is applied to them and must not be overridden.
        (content as? android.view.ViewGroup)?.let { vg ->
            if (vg.childCount > 0) {
                val child = vg.getChildAt(0)
                val idName = try { resources.getResourceEntryName(child.id) } catch (_: Throwable) { "" }
                if (idName != "chatRoot" && idName != "channelRoot") {
                    child?.setBackgroundColor(black)
                }
            }
        }
    }
}
