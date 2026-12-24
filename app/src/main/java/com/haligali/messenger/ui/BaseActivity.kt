package com.haligali.messenger.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Фабрика должна встать до setContentView() наследника, иначе статичные
        // TextView из layout получат только обход дерева после инфляции.
        com.haligali.messenger.util.FontPrefs.install(this)
        applyAmoledBlack()
    }

    override fun onContentChanged() {
        super.onContentChanged()
        // Страховка для экранов/диалогов, где фабрика не сработала или контент
        // был добавлен программно: обходим дерево и выставляем выбранный шрифт.
        com.haligali.messenger.util.FontPrefs.applyRecursive(window?.decorView)
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        applyAmoledBlack()
        com.haligali.messenger.util.FontPrefs.applyRecursive(window?.decorView)
    }

    override fun onResume() {
        super.onResume()
        // Если мини-приложение свёрнуто, его плашка должна быть доступна на любом экране.
        com.haligali.messenger.miniapp.MiniAppHost.onActivityResume(this)
    }

    override fun onDestroy() {
        com.haligali.messenger.miniapp.MiniAppHost.onActivityDestroyed(this)
        super.onDestroy()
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
