package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.haligali.messenger.R
import org.json.JSONObject
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Веб-мини-приложение: HTML/JS, загружаемый по URL.
 * Работает внутри WebView с JS-мостом Hydra (аналог Telegram.WebApp).
 */
class WebMiniApp(val manifest: MiniAppManifest) : MiniApp {
    override val id: String = manifest.id

    // Подписанный сервером initData (см. Bridge.initData()). null — ещё не получен,
    // тогда мост отдаёт прежнюю неподписанную строку (dev-фолбэк). volatile: пишется
    // из фонового потока получения подписи, читается из JS-моста/UI-потока.
    @Volatile
    internal var signedInitData: String? = null

    // Страница завершила загрузку: нужно, чтобы донести подпись, если она пришла
    // позже onPageFinished (страница читает window.__HYDRA_INIT_DATA).
    @Volatile
    private var pageLoaded = false

    override fun open(activity: Activity) {
        // Полноэкранный режим или bottom sheet по настройке манифеста.
        MiniAppHost.show(activity, this, bottomSheet = !manifest.fullscreen)
    }
    override val title: String = manifest.title
    override val subtitle: String = manifest.subtitle
    override val permissions: List<String> = manifest.permissions

    override fun createView(activity: Activity): View {
        val root = FrameLayout(activity)

        // WebView занимает всю область корня; поверх него progress + экран ошибки.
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
        root.addView(webView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // ProgressBar поверх WebView во время загрузки.
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        progress.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(activity, 3))
        progress.max = 100
        progress.progress = 0
        progress.visibility = View.GONE
        root.addView(progress)

        // Экран ошибки загрузки с кнопкой «Повторить».
        val errorView = LinearLayout(activity)
        errorView.orientation = LinearLayout.VERTICAL
        errorView.gravity = Gravity.CENTER
        errorView.setPadding(dp(activity, 24), dp(activity, 24), dp(activity, 24), dp(activity, 24))
        errorView.visibility = View.GONE
        val errorText = TextView(activity)
        errorText.text = activity.getString(R.string.miniapp_host_load_error)
        errorText.setTextColor(activity.getColor(R.color.chats_text_primary))
        errorText.textSize = 15f
        errorText.gravity = Gravity.CENTER
        errorText.maxLines = 3
        errorText.ellipsize = android.text.TextUtils.TruncateAt.END
        val textLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        textLp.gravity = Gravity.CENTER
        errorText.layoutParams = textLp
        errorView.addView(errorText)
        val retryBtn = Button(activity)
        retryBtn.text = activity.getString(R.string.retry)
        retryBtn.setTextColor(activity.getColor(R.color.chats_text_primary))
        retryBtn.background = activity.getDrawable(R.drawable.bg_chat_header_island_circle)
        retryBtn.setPadding(dp(activity, 16), dp(activity, 10), dp(activity, 16), dp(activity, 10))
        retryBtn.setAllCaps(false)
        retryBtn.visibility = View.VISIBLE
        val btnLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        btnLp.gravity = Gravity.CENTER
        btnLp.topMargin = dp(activity, 12)
        retryBtn.layoutParams = btnLp
        errorView.addView(retryBtn)
        root.addView(errorView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                activity.runOnUiThread {
                    progress.progress = newProgress
                    progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                val scheme = try { java.net.URL(url).protocol } catch (t: Throwable) { "" }
                if (scheme != "https" && scheme != "http") return true
                val allowedHost = try { java.net.URL(manifest.url).host?.lowercase() } catch (t: Throwable) { null }
                val reqHost = try { java.net.URL(url).host?.lowercase() } catch (t: Throwable) { null } ?: return true
                if (allowedHost != null && isAllowedNavigationHost(allowedHost, reqHost)) return false
                // Внешние ссылки (документация, оплата и т.п.) открываем в браузере,
                // а не молча блокируем переход.
                try {
                    view?.context?.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                activity.runOnUiThread {
                    progress.visibility = View.VISIBLE
                    progress.progress = 0
                    errorView.visibility = View.GONE
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                activity.runOnUiThread { progress.visibility = View.GONE }
                // Если подпись уже получена — отдаём её странице после загрузки.
                signedInitData?.takeIf { it.isNotEmpty() }?.let { pushInitData(activity, webView, it) }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                // Ошибка subresource (картинка/скрипт рекламы и т.п.) не должна
                // закрывать всё мини-приложение экраном ошибки.
                if (request?.isForMainFrame != true) return
                activity.runOnUiThread {
                    progress.visibility = View.GONE
                    errorView.visibility = View.VISIBLE
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                // Показываем ошибку только для основного документа, не для subresource.
                if (request?.isForMainFrame == true) {
                    activity.runOnUiThread {
                        progress.visibility = View.GONE
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
        }

        val bridge = WebMiniAppBridge(activity, this, webView)
        webView.addJavascriptInterface(bridge, "Hydra")

        // initData подписывает только сервер (см. CONTRACT): секрет MINIAPP_SECRET
        // не хранится в APK. Получаем подпись в фоне и ждём не дольше ~2 c, чтобы
        // не задерживать открытие: если не успели — грузим страницу с dev-фолбэком,
        // а подпись донесём в JS, когда она придёт (страница уже загружена).
        val initThread = Thread {
            val signed = try { CatalogApi.fetchSignedInitData(activity, manifest.id) } catch (_: Throwable) { "" }
            if (signed.isNotEmpty()) {
                signedInitData = signed
                if (pageLoaded) pushInitData(activity, webView, signed)
            }
        }
        initThread.start()
        try { initThread.join(2000) } catch (_: InterruptedException) {}

        // Маскируем WebView-маркер (`; wv` / Version/4.0): многие внешние сайты
        // (например MAX) блокируют вход из WebView, но оставляем HydraApp для Caddy.
        val baseUa = webView.settings.userAgentString
            .replace("; wv", "")
            .replace(Regex(" Version/[0-9.]+"), "")
        webView.settings.userAgentString = baseUa + " HydraApp/1.0"
        val url = manifest.url
        if (url.isNotEmpty()) {
            webView.loadUrl(url)
        } else {
            webView.loadDataWithBaseURL(null, "<html><body style='color:#fff;background:#111318'>Нет URL</body></html>", "text/html", "UTF-8", null)
        }

        retryBtn.setOnClickListener {
            errorView.visibility = View.GONE
            progress.visibility = View.VISIBLE
            progress.progress = 0
            webView.reload()
        }

        return root
    }

    private fun isAllowedNavigationHost(allowedHost: String, reqHost: String): Boolean {
        val allowed = allowedHost.lowercase().removePrefix("www.")
        val req = reqHost.lowercase().removePrefix("www.")
        val root = if (allowed.count { it == '.' } >= 2) allowed.substringAfter('.') else allowed
        if (req == root || req.endsWith(".$root")) return true
        if (root == "max.ru" || root == "oneme.ru" || root == "vk.ru" || root == "vk.com") {
            val extra = listOf("max.ru", "oneme.ru", "vk.ru", "vk.com", "ok.ru", "mail.ru")
            return extra.any { req == it || req.endsWith(".$it") }
        }
        return false
    }

    override fun createWidget(context: Context): View {
        val root = android.widget.FrameLayout(context)
        val bg = android.graphics.drawable.GradientDrawable()
        bg.cornerRadius = dp(context, 14).toFloat()
        bg.setColor(0xCC1A1D24.toInt())
        bg.setStroke(dp(context, 1), 0x33FFFFFF)
        root.background = bg
        root.elevation = dp(context, 4).toFloat()
        root.clipToOutline = true

        // Для погоды добавляем анимированную иконку (дождь/снег/солнце и т.д.).
        if (id == "weather_app") {
            val anim = WeatherAnimView(context)
            anim.tag = "weather_anim"
            val animLp = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
            anim.layoutParams = animLp
            anim.alpha = 0.95f
            root.addView(anim)
        }

        val container = LinearLayout(context)
        container.orientation = LinearLayout.VERTICAL
        // Компактные отступы: виджет стал ниже/уже, текст не должен обрезаться.
        container.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
        val containerLp = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        )
        container.layoutParams = containerLp

        val titleTv = TextView(context)
        titleTv.text = title
        titleTv.setTextColor(0xFFFFFFFF.toInt())
        titleTv.textSize = 13f
        com.haligali.messenger.util.FontPrefs.applyStyle(titleTv, android.graphics.Typeface.BOLD)
        // Лёгкая тень: текст остаётся читаемым поверх погодной анимации/облаков.
        titleTv.setShadowLayer(dp(context, 2).toFloat(), 0f, dp(context, 1).toFloat(), 0x99000000.toInt())
        // Название города/валюты не рвём по буквам: одна строка, аккуратное усечение.
        titleTv.maxLines = 1
        titleTv.ellipsize = android.text.TextUtils.TruncateAt.END
        titleTv.setSingleLine(true)
        titleTv.tag = "title"
        container.addView(titleTv)

        val subTv = TextView(context)
        subTv.text = subtitle
        subTv.setTextColor(0xFFFFFFFF.toInt())
        subTv.textSize = 12f
        com.haligali.messenger.util.FontPrefs.applyStyle(subTv, android.graphics.Typeface.BOLD)
        subTv.setShadowLayer(dp(context, 2).toFloat(), 0f, dp(context, 1).toFloat(), 0x99000000.toInt())
        subTv.maxLines = 2
        subTv.ellipsize = android.text.TextUtils.TruncateAt.END
        subTv.tag = "subtitle"
        container.addView(subTv)

        root.addView(container)
        if (id == "vpn_indicator") {
            applyVpnStatusWidget(context, root)
        } else {
            applyWidgetData(context, root)
        }
        return root
    }

    override fun refreshWidget(context: Context, view: View) {
        if (id == "vpn_indicator") {
            applyVpnStatusWidget(context, view)
        } else {
            applyWidgetData(context, view)
        }
    }

    /**
     * VPN-индикатор обновляется нативно, без открытой веб-страницы:
     * статус читается локально из ConnectivityManager, поэтому виджет
     * остаётся актуальным после включения/выключения VPN.
     */
    private fun applyVpnStatusWidget(context: Context, view: View) {
        val active = VpnStatus.isActive(context)
        val titleTv = view.findViewWithTag<TextView>("title")
        val subTv = view.findViewWithTag<TextView>("subtitle")
        titleTv?.text = context.getString(R.string.vpn_widget_title)
        subTv?.text = context.getString(
            if (active) R.string.vpn_widget_on else R.string.vpn_widget_off
        )
        subTv?.setTextColor(if (active) 0xFF4CD964.toInt() else 0xFFFF6B6B.toInt())
        // Цветная рамка карточки усиливает считываемость статуса.
        val border = if (active) 0x994CD964.toInt() else 0x99FF6B6B.toInt()
        (view.background as? android.graphics.drawable.GradientDrawable)
            ?.setStroke(dp(context, 1), border)
    }

    private fun applyWidgetData(context: Context, view: View) {
        try {
            val sp = context.getSharedPreferences("miniapp_widget_${id}", Context.MODE_PRIVATE)
            val json = sp.getString("data", null) ?: return
            val o = JSONObject(json)
            val titleTv = view.findViewWithTag<TextView>("title")
            val subTv = view.findViewWithTag<TextView>("subtitle")

            // Виджет «Мосты»: статус Telegram-аккаунта и число чатов в мосте.
            if (id == "bridge") {
                val status = o.optString("status", "")
                if (status.isNotEmpty()) {
                    val connected = status == "connected"
                    val synced = o.optInt("synced", 0)
                    val selected = o.optInt("selected", 0)
                    val count = if (synced > 0) synced else selected
                    if (titleTv != null) titleTv.text = "Мосты"
                    if (subTv != null) {
                        subTv.text = when {
                            connected && count > 0 -> "✓ " + count + " " + (if (count == 1) "чат" else "чатов")
                            connected -> "✓ Подключён"
                            status == "connecting" || status == "code_sent" || status == "password_needed" -> "Подключение…"
                            else -> "Не подключён"
                        }
                    }
                    return
                }
            }

            val city = o.optString("city", "")
            val temp = o.optString("temp", "")
            val desc = o.optString("desc", "")
            var code = if (o.has("code")) o.optInt("code", -1) else -1
            if (city.isNotEmpty()) {
                if (titleTv != null) titleTv.text = city
                if (subTv != null) subTv.text = if (temp.isNotEmpty()) temp + (if (desc.isNotEmpty()) " · $desc" else "") else desc
                // Если code не сохранён (старые данные/кэш web-страницы), выводим по описанию.
                if (code < 0) code = inferWeatherCode(desc)
                (view.findViewWithTag<View>("weather_anim") as? WeatherAnimView)?.setWeather(code)
                return
            }

            val from = o.optString("from", "")
            val to = o.optString("to", "")
            val rate = o.optString("rate", "")
            if (from.isNotEmpty() && to.isNotEmpty()) {
                if (titleTv != null) titleTv.text = "$from → $to"
                if (subTv != null && rate.isNotEmpty()) subTv.text = rate
                return
            }

            // Универсальный формат для простых индикаторов:
            // {title, value, tone: "ok"|"bad"|"warn"}. Позволяет делать
            // текстовые виджеты без отдельной отрисовки под каждый id.
            val value = o.optString("value", "")
            if (value.isNotEmpty()) {
                if (titleTv != null) titleTv.text = o.optString("title", title)
                if (subTv != null) {
                    subTv.text = value
                    subTv.setTextColor(widgetToneColor(o.optString("tone", "")))
                }
            }
        } catch (t: Throwable) {
        }
    }

    private fun widgetToneColor(tone: String): Int = when (tone.lowercase()) {
        "ok", "on", "success" -> 0xFF4CD964.toInt()
        "bad", "off", "error" -> 0xFFFF6B6B.toInt()
        "warn", "warning" -> 0xFFFFB020.toInt()
        else -> 0xFFFFFFFF.toInt()
    }

    /** Фолбэк: угадываем код погоды по русскому описанию (для старых сохранённых данных). */
    private fun inferWeatherCode(desc: String): Int {
        val d = desc.lowercase()
        return when {
            d.isBlank() -> -1
            d.contains("гроз") -> 95
            d.contains("град") -> 96
            d.contains("ливен") -> 80
            d.contains("снег") || d.contains("снеж") -> 73
            d.contains("ледян") && d.contains("дожд") -> 66
            d.contains("морос") -> 53
            d.contains("дожд") -> 63
            d.contains("туман") -> 45
            d.contains("пасмур") -> 3
            d.contains("перемен") || d.contains("облач") -> 2
            d.contains("ясн") -> 0
            else -> -1
        }
    }

    /** Передаёт подписанный initData в JS-контекст страницы (страница читает window.__HYDRA_INIT_DATA). */
    private fun pushInitData(activity: Activity, webView: WebView, signed: String) {
        activity.runOnUiThread {
            try {
                webView.evaluateJavascript("window.__HYDRA_INIT_DATA=${JSONObject.quote(signed)};", null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}

/**
 * JS-мост для веб-мини-приложений (аналог Telegram.WebApp).
 * Доступен в JS как window.Hydra.
 */
class WebMiniAppBridge(
    private val activity: Activity,
    private val app: WebMiniApp,
    private val webView: WebView? = null
) {
    private val context: Context = activity.applicationContext

    // ---------- Пользователь и разрешения ----------

    @JavascriptInterface
    fun getUserId(): String? {
        if (!isTrustedOrigin()) return null
        return try {
            val jid = com.haligali.messenger.XmppManager.get(context).ownBareJid()
            if (jid.isNullOrBlank() || jid.startsWith("null@") || jid.startsWith("@")) null else jid
        } catch (t: Throwable) {
            null
        }
    }

    private fun isTrustedOrigin(): Boolean {
        val url = webView?.url ?: return false
        val host = try { java.net.URL(url).host?.lowercase() } catch (t: Throwable) { null } ?: return false
        val allowedHost = try { java.net.URL(app.manifest.url).host?.lowercase() } catch (t: Throwable) { null }
        if (allowedHost != null && host == allowedHost) return true
        // Trusted Hydra mini-app domains
        val trusted = listOf("hydrachat.online", "vps.cluster.h2onetwork.pro", "h2onetwork.pro")
        return trusted.any { host == it || host.endsWith(".$it") }
    }

    @JavascriptInterface
    fun getChatId(): String? {
        // Чат передаётся при открытии из контекста; пока null.
        return null
    }

    private fun hasAppPermission(permission: MiniAppPermission): Boolean {
        // Манифест, с которым открыто приложение (важно для запуска из комнаты),
        // плюс актуальный каталог — permissions могли появиться после открытия.
        return MiniAppPermissions.has(app.manifest, permission) ||
            MiniAppPermissions.has(MiniAppRegistry.manifest(app.id), permission)
    }

    @JavascriptInterface
    fun hasPermission(permission: String): Boolean {
        val p = MiniAppPermission.fromKey(permission) ?: return false
        return hasAppPermission(p)
    }

    /**
     * Локальный статус VPN: true/false. Доступен только доверенному origin
     * и только при разрешении vpn_status в манифесте. Наружу отдаётся
     * единственный бит, без идентификаторов сетей и адресов.
     */
    @JavascriptInterface
    fun getVpnStatus(): Boolean {
        if (!isTrustedOrigin()) return false
        if (!hasAppPermission(MiniAppPermission.VPN_STATUS)) return false
        return VpnStatus.isActive(context)
    }

    // ---------- initData (подписанная строка) ----------

    @JavascriptInterface
    fun initData(): String {
        // Подписанную строку выдаёт сервер (POST /api/v1/miniapps/initdata): секрет
        // MINIAPP_SECRET хранится только на сервере (Telegram-модель — платформа
        // подписывает). Пока подписи нет (офлайн/таймаут) — прежняя неподписанная
        // строка (dev-фолбэк).
        app.signedInitData?.takeIf { it.isNotEmpty() }?.let { return it }

        val userId = getUserId() ?: ""
        val chatId = getChatId() ?: ""
        val authDate = (System.currentTimeMillis() / 1000).toString()
        val queryId = java.util.UUID.randomUUID().toString()

        val params = linkedMapOf(
            "auth_date" to authDate,
            "chat" to chatId,
            "query_id" to queryId,
            "user" to userId
        )
        // Dev-mode: клиент не подписывает initData (секрет не хранится в APK).
        // Сервер принимает без подписи (недоверенный режим).

        // URL-encoded строка (как Telegram initData).
        return params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
    }

    @JavascriptInterface
    fun rateApp(score: Int): Boolean {
        val result = postMiniApp("rating", org.json.JSONObject().put("score", score))
        if (result) MiniAppRatingStore.setUserRating(context, app.id, score) // локальный кэш my_rating
        return result
    }

    @JavascriptInterface
    fun reviewApp(text: String): Boolean {
        val result = postMiniApp("review", org.json.JSONObject().put("text", text))
        if (result) MiniAppRatingStore.addReview(context, app.id, text) // локальный кэш отзывов
        return result
    }

    /** Установлен ли элемент для текущего пользователя (user_item: локальные prefs + сервер). */
    @JavascriptInterface
    fun getInstalledState(): Boolean {
        val installed = MiniAppRegistry.isInstalled(context, app.id)
        alignInstalledStateAsync() // подтягиваем серверное состояние user_item в фоне
        return installed
    }

    private fun alignInstalledStateAsync() {
        Thread {
            try {
                val url = java.net.URL("https://hydrachat.online/api/v1/catalog/${app.id}")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 12000
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = org.json.JSONObject(text)
                    val viewer = o.optJSONObject("viewer")
                    val serverInstalled = viewer?.optBoolean("installed", false) ?: false
                    // Сервер — источник установок: если там установлено, гарантируем локально.
                    // Не удаляем локально — локальный набор может опережать сервер.
                    if (serverInstalled && !MiniAppRegistry.isInstalled(context, app.id)) {
                        MiniAppRegistry.install(context, app.id)
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    private fun postMiniApp(endpoint: String, extra: org.json.JSONObject): Boolean {
        return try {
            val url = java.net.URL("https://hydrachat.online/api/public/miniapps/${app.id}/$endpoint")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            val body = org.json.JSONObject()
            body.put("initData", initData())
            val keys = extra.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                body.put(k, extra.get(k))
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (t: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun initDataUnsafe(): String {
        val obj = JSONObject()
        obj.put("user", JSONObject().put("id", getUserId() ?: ""))
        obj.put("chat", getChatId() ?: JSONObject.NULL)
        obj.put("auth_date", System.currentTimeMillis() / 1000)
        obj.put("query_id", java.util.UUID.randomUUID().toString())
        return obj.toString()
    }

    // ---------- Тема ----------

    @JavascriptInterface
    fun themeParams(): String {
        val obj = JSONObject()
        obj.put("bg_color", "#111318")
        obj.put("text_color", "#FFFFFF")
        obj.put("hint_color", "#A9ABB1")
        obj.put("link_color", "#4A90D9")
        obj.put("button_color", "#4A90D9")
        obj.put("button_text_color", "#FFFFFF")
        obj.put("secondary_bg_color", "#1A1D24")
        return obj.toString()
    }

    @JavascriptInterface
    fun colorScheme(): String = "dark"

    // ---------- Виджет ----------

    @JavascriptInterface
    fun setWidgetData(json: String) {
        try {
            val sp = context.getSharedPreferences("miniapp_widget_${app.id}", Context.MODE_PRIVATE)
            sp.edit().putString("data", json).apply()
        } catch (t: Throwable) {
        }
    }

    @JavascriptInterface
    fun getWidgetData(): String? {
        return try {
            val sp = context.getSharedPreferences("miniapp_widget_${app.id}", Context.MODE_PRIVATE)
            sp.getString("data", null)
        } catch (t: Throwable) {
            null
        }
    }

    // ---------- MainButton / BackButton ----------

    @JavascriptInterface
    fun mainButtonSetText(text: String) {
        // Нативная MainButton пока не реализована; side-effect убран.
    }

    @JavascriptInterface
    fun mainButtonShow() {
        // Заглушка: в будущем показать нативную кнопку.
    }

    @JavascriptInterface
    fun mainButtonHide() {
        // Заглушка.
    }

    @JavascriptInterface
    fun backButtonShow() {
        // Нативный header уже имеет кнопку «Назад».
    }

    @JavascriptInterface
    fun backButtonHide() {
        // Заглушка.
    }

    // ---------- HapticFeedback ----------

    @JavascriptInterface
    fun hapticImpact(style: String) {
        vibrate(50)
    }

    @JavascriptInterface
    fun hapticSelection() {
        vibrate(10)
    }

    @JavascriptInterface
    fun hapticNotification(type: String) {
        vibrate(100)
    }

    // ---------- CloudStorage ----------

    @JavascriptInterface
    fun cloudStorageGet(key: String): String? {
        return try {
            val sp = context.getSharedPreferences("miniapp_cloud_${app.id}", Context.MODE_PRIVATE)
            sp.getString(key, null)
        } catch (t: Throwable) {
            null
        }
    }

    @JavascriptInterface
    fun cloudStorageSet(key: String, value: String): Boolean {
        return try {
            val sp = context.getSharedPreferences("miniapp_cloud_${app.id}", Context.MODE_PRIVATE)
            sp.edit().putString(key, value).apply()
            true
        } catch (t: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun cloudStorageRemove(key: String): Boolean {
        return try {
            val sp = context.getSharedPreferences("miniapp_cloud_${app.id}", Context.MODE_PRIVATE)
            sp.edit().remove(key).apply()
            true
        } catch (t: Throwable) {
            false
        }
    }

    // ---------- Управление ----------

    @JavascriptInterface
    fun close() {
        activity.runOnUiThread {
            MiniAppHost.close(activity)
        }
    }

    @JavascriptInterface
    fun openLink(url: String) {
        try {
            val uri = android.net.Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "https") return
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
            activity.startActivity(intent)
        } catch (t: Throwable) {
        }
    }

    @JavascriptInterface
    fun log(message: String) {
        // Use DiagLog for consistent on-device logging (P1-04).
        com.haligali.messenger.util.DiagLog.d("WebMiniApp", "[${app.id}] $message")
    }

    // ---------- Вспомогательные ----------

    private fun vibrate(ms: Long) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                mgr.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(android.os.VibrationEffect.createOneShot(ms, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(ms)
            }
        } catch (t: Throwable) {
        }
    }

    private fun hmacSha256(key: String, data: String): String {
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val bytes = mac.doFinal(data.toByteArray(Charsets.UTF_8))
            bytes.joinToString("") { "%02x".format(it) }
        } catch (t: Throwable) {
            ""
        }
    }
}
