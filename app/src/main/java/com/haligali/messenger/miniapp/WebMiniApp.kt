package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.Context
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * Веб-мини-приложение: HTML/JS, загружаемый по URL.
 * Работает внутри WebView с JS-мостом Hydra.
 * Используется сторонними разработчиками.
 */
class WebMiniApp(val manifest: MiniAppManifest) : MiniApp {
    override val id: String = manifest.id
    override val title: String = manifest.title
    override val subtitle: String = manifest.subtitle
    override val permissions: List<String> = manifest.permissions

    override fun createView(activity: Activity): View {
        val webView = WebView(activity)
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.textZoom = 100
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        webView.setBackgroundColor(0xFF111318.toInt())
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Блокируем навигацию на внешние URL — только исходный URL.
                val url = request?.url?.toString() ?: return true
                return !url.startsWith(manifest.url)
            }
        }

        val bridge = WebMiniAppBridge(activity, this)
        webView.addJavascriptInterface(bridge, "Hydra")

        val url = manifest.url
        if (url.isNotEmpty()) {
            webView.loadUrl(url)
        } else {
            webView.loadDataWithBaseURL(null, "<html><body style='color:#fff;background:#111318'>Нет URL</body></html>", "text/html", "UTF-8", null)
        }

        return webView
    }

    override fun createWidget(context: Context): View {
        val container = LinearLayout(context)
        container.orientation = LinearLayout.VERTICAL
        container.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
        container.setBackgroundColor(0xCC1A1D24.toInt())

        val titleTv = TextView(context)
        titleTv.text = title
        titleTv.setTextColor(0xFFFFFFFF.toInt())
        titleTv.textSize = 14f
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD)
        titleTv.tag = "title"
        container.addView(titleTv)

        val subTv = TextView(context)
        subTv.text = subtitle
        subTv.setTextColor(0xFFA9ABB1.toInt())
        subTv.textSize = 11f
        subTv.tag = "subtitle"
        container.addView(subTv)

        // Показываем сохранённые данные виджета (если есть).
        applyWidgetData(context, container)

        return container
    }

    override fun refreshWidget(context: Context, view: View) {
        applyWidgetData(context, view)
    }

    private fun applyWidgetData(context: Context, view: View) {
        try {
            val sp = context.getSharedPreferences("miniapp_widget_${id}", Context.MODE_PRIVATE)
            val json = sp.getString("data", null) ?: return
            val o = org.json.JSONObject(json)
            val titleTv = view.findViewWithTag<TextView>("title")
            val subTv = view.findViewWithTag<TextView>("subtitle")
            // Погода
            val city = o.optString("city", "")
            val temp = o.optString("temp", "")
            val desc = o.optString("desc", "")
            if (city.isNotEmpty()) {
                if (titleTv != null) titleTv.text = city
                if (subTv != null) subTv.text = if (temp.isNotEmpty()) temp + (if (desc.isNotEmpty()) " · $desc" else "") else desc
                return
            }
            // Курс валют
            val from = o.optString("from", "")
            val to = o.optString("to", "")
            val rate = o.optString("rate", "")
            if (from.isNotEmpty() && to.isNotEmpty()) {
                if (titleTv != null) titleTv.text = "$from → $to"
                if (subTv != null && rate.isNotEmpty()) subTv.text = rate
            }
        } catch (t: Throwable) {
        }
    }

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}

/**
 * JS-мост для веб-мини-приложений.
 * Доступен в JS как window.Hydra.
 */
class WebMiniAppBridge(
    private val activity: Activity,
    private val app: WebMiniApp
) {
    @JavascriptInterface
    fun getUserId(): String? {
        return try {
            com.haligali.messenger.XmppManager.get(activity.applicationContext).ownBareJid()
        } catch (t: Throwable) {
            null
        }
    }

    @JavascriptInterface
    fun hasPermission(permission: String): Boolean {
        val p = MiniAppPermission.fromKey(permission) ?: return false
        return MiniAppPermissions.has(MiniAppRegistry.manifest(app.id), p)
    }

    @JavascriptInterface
    fun currentChat(): String? {
        // Контекст чата не передаётся для веб-приложений по умолчанию.
        return null
    }

    @JavascriptInterface
    fun sendMessage(text: String): Boolean {
        // Отправка сообщений требует разрешения CHAT и chatId.
        // Для веб-приложений пока не поддерживается (нет chatId).
        return false
    }

    @JavascriptInterface
    fun close() {
        activity.runOnUiThread {
            MiniAppHost.close(activity)
        }
    }

    @JavascriptInterface
    fun setTitle(title: String) {
        // Можно обновить заголовок в будущем.
    }

    @JavascriptInterface
    fun setWidgetData(json: String) {
        // Сохраняем данные виджета для последующего отображения.
        try {
            val sp = activity.getSharedPreferences("miniapp_widget_${app.id}", Context.MODE_PRIVATE)
            sp.edit().putString("data", json).apply()
        } catch (t: Throwable) {
        }
    }

    @JavascriptInterface
    fun getWidgetData(): String? {
        return try {
            val sp = activity.getSharedPreferences("miniapp_widget_${app.id}", Context.MODE_PRIVATE)
            sp.getString("data", null)
        } catch (t: Throwable) {
            null
        }
    }

    @JavascriptInterface
    fun log(message: String) {
        android.util.Log.d("WebMiniApp", "[${app.id}] $message")
    }
}