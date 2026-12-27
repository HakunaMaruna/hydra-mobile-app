package com.haligali.messenger.miniapp

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * Универсальная карточка виджета: рендерит HTML/JS-страницу из API
 * (widget.url) в WebView с тем же JS-мостом Hydra, что и мини-приложения.
 *
 * В APK нет ни одного id-специфичного рендера (VPN/погода/мосты/валюта):
 * внешний вид и логика виджета полностью определяются серверной сущностью.
 */
@SuppressLint("SetJavaScriptEnabled")
class WebWidgetView(
    private val host: Activity,
    val widget: WidgetManifest
) : FrameLayout(host) {
    private val webView: WebView = WebView(host)

    init {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xCC1A1D24.toInt())
            setStroke(dp(1), 0x33FFFFFF)
        }
        background = bg
        elevation = dp(4).toFloat()
        clipToOutline = true

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            textZoom = 100
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex(" Version/[0-9.]+"), "") + " HydraApp/1.0"
        }
        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isFocusable = false
        webView.isFocusableInTouchMode = false
        webView.isClickable = false
        webView.isLongClickable = false

        val urlAllowed = isTrustedWidgetUrl(widget.url)
        val bridge = if (urlAllowed) {
            val miniApp = WebMiniApp(widget.toMiniAppManifest())
            WebMiniAppBridge(
                host,
                miniApp,
                webView,
                widget.miniappId.ifBlank { widget.id }
            ).also { webView.addJavascriptInterface(it, "Hydra") }
        } else {
            // Недоверенный (не-https) URL: мост не устанавливаем и ничего не грузим.
            null
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                bridge?.refreshTrust()
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                bridge?.refreshTrust()
            }
        }
        addView(webView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        if (urlAllowed) webView.loadUrl(widget.url)
    }

    fun refresh() {
        try { webView.reload() } catch (_: Exception) {}
    }

    fun destroy() {
        try {
            webView.stopLoading()
            webView.removeJavascriptInterface("Hydra")
            webView.destroy()
        } catch (_: Exception) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
