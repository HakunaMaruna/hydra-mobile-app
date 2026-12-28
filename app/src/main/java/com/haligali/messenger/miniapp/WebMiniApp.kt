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

/** Разрешены только валидные https-URL (без file/content/data и голого http). */
internal fun isHttpsUrl(url: String): Boolean {
    if (url.isBlank()) return false
    return try {
        val parsed = java.net.URL(url)
        parsed.protocol.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }
}

/**
 * Виджетам разрешаем только доверенные домены Hydra: JS-мост Hydra не должен
 * быть доступен произвольному https-хосту, подставленному в widget.url.
 */
internal fun isTrustedWidgetUrl(url: String): Boolean {
    if (!isHttpsUrl(url)) return false
    val host = try {
        java.net.URL(url).host?.lowercase(java.util.Locale.US)
    } catch (_: Exception) {
        null
    } ?: return false
    val trusted = listOf("hydrachat.online", "vps.cluster.h2onetwork.pro", "h2onetwork.pro")
    return trusted.any { host == it || host.endsWith(".$it") }
}

/** Имена JS-событий, которые нативный хост отправляет в страницу мини-приложения. */
internal const val JS_EVENT_MAIN_BUTTON_CLICK = "mainButtonClicked"
internal const val JS_EVENT_BACK_BUTTON_CLICK = "backButtonClicked"

/** Максимальная длина подписи нативной MainButton (защита от гигантских строк из JS). */
private const val MAX_MAIN_BUTTON_TEXT_LENGTH = 200

/**
 * Нативные элементы управления, которые хост мини-приложения (MiniAppHost)
 * предоставляет WebMiniApp: нижняя кнопка MainButton.
 */
internal interface MiniAppChrome {
    fun applyMainButton(visible: Boolean, text: String)
}

/**
 * Веб-мини-приложение: HTML/JS, загружаемый по URL.
 * Работает внутри WebView с JS-мостом Hydra (аналог Telegram.WebApp).
 */
class WebMiniApp(val manifest: MiniAppManifest) : MiniApp {
    override val id: String = manifest.id

    // Состояние MainButton/BackButton. Пишется из UI-потока (мост переносит
    // вызовы JS в UI-поток), volatile — для безопасного чтения из JS-потока/при attach.
    @Volatile
    internal var mainButtonVisible: Boolean = false
    @Volatile
    internal var mainButtonText: String = ""
    // Перехват системного back включается только через backButtonShow и
    // снимается через backButtonHide.
    @Volatile
    internal var backInterceptEnabled: Boolean = false
    // true, если JS-обёртка подписана на backButtonClicked (backButtonSetListener).
    @Volatile
    internal var backSubscribed: Boolean = false
    // Поколение страницы: растёт в onPageStarted. Отложенные JS-вызовы старой
    // страницы не должны применять состояние к уже загружающейся новой.
    @Volatile
    internal var pageGeneration: Int = 0

    @Volatile
    private var chrome: MiniAppChrome? = null

    /** Хост регистрирует колбэк нативной кнопки; null — отцепить при закрытии. */
    internal fun attachChrome(chrome: MiniAppChrome?) {
        this.chrome = chrome
        chrome?.applyMainButton(mainButtonVisible, mainButtonText)
    }

    /** Применяет текущее состояние MainButton к нативному хосту (UI-поток). */
    internal fun applyMainButtonState() {
        chrome?.applyMainButton(mainButtonVisible, mainButtonText)
    }

    /** Сброс кнопок при переходе/перезагрузке страницы. */
    internal fun resetMiniAppUi() {
        mainButtonVisible = false
        mainButtonText = ""
        backInterceptEnabled = false
        backSubscribed = false
        chrome?.applyMainButton(false, "")
    }

    /** Клик по нативной кнопке -> событие mainButtonClicked в JS. */
    internal fun dispatchMainButtonClick() {
        bridge?.dispatchJsEvent(JS_EVENT_MAIN_BUTTON_CLICK)
    }

    /**
     * Обработка системного/шапочного back: если перехват включён и JS подписан
     * на событие — отправляем backButtonClicked и не закрываем хост; иначе
     * возвращаем false, чтобы хост выполнил обычное закрытие.
     */
    internal fun handleBackPressed(): Boolean {
        if (!backInterceptEnabled || !backSubscribed) return false
        val b = bridge ?: return false
        if (!b.isTrustedOrigin()) return false
        b.dispatchJsEvent(JS_EVENT_BACK_BUTTON_CLICK)
        return true
    }

    // Подписанный сервером initData (см. Bridge.initData()). null — ещё не получен,
    // тогда мост отдаёт прежнюю неподписанную строку (dev-фолбэк). volatile: пишется
    // из фонового потока получения подписи, читается из JS-моста/UI-потока.
    @Volatile
    internal var signedInitData: String? = null

    // Страница завершила загрузку: нужно, чтобы донести подпись, если она пришла
    // позже onPageFinished (страница читает window.__HYDRA_INIT_DATA).
    @Volatile
    private var pageLoaded = false

    // JS calls arrive on a WebView thread. Reading WebView.getUrl() there is a
    // StrictMode violation (and not thread-safe), so the trusted-origin flag is
    // computed on the UI thread and only read from the bridge.
    @Volatile
    private var bridge: WebMiniAppBridge? = null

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
                if (!isHttpsUrl(manifest.url)) return true
                val url = request?.url?.toString() ?: return true
                val parsed = try { java.net.URL(url) } catch (_: Exception) { return true }
                val scheme = parsed.protocol?.lowercase() ?: return true
                if (scheme != "https" && scheme != "http") return true
                val allowedHost = try { java.net.URL(manifest.url).host?.lowercase() } catch (_: Exception) { null }
                val reqHost = parsed.host?.lowercase() ?: return true
                // Внутри WebView разрешаем только https-переходы на доверенный хост.
                if (scheme == "https" && allowedHost != null && isAllowedNavigationHost(allowedHost, reqHost)) return false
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
                // Новая страница — новое поколение: отложенные вызовы прошлой
                // страницы не должны менять кнопки уже загружающейся.
                pageGeneration++
                bridge?.refreshTrust()
                // Новая страница — сбрасываем кнопки, пока её JS не попросит обратно.
                resetMiniAppUi()
                activity.runOnUiThread {
                    progress.visibility = View.VISIBLE
                    progress.progress = 0
                    errorView.visibility = View.GONE
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                bridge?.refreshTrust()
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
        this.bridge = bridge
        val urlAllowed = isHttpsUrl(manifest.url)
        if (urlAllowed) {
            webView.addJavascriptInterface(bridge, "Hydra")
        }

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
        if (urlAllowed) {
            webView.loadUrl(url)
        } else {
            // Не-https (и пустой) URL не загружаем: показываем безопасную заглушку.
            val fallback = if (url.isBlank()) "Нет URL" else "Приложение недоступно: требуется защищённое соединение"
            webView.loadDataWithBaseURL(
                null,
                "<html><body style='color:#fff;background:#111318'>$fallback</body></html>",
                "text/html",
                "UTF-8",
                null
            )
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

    /** Передаёт подписанный initData в JS-контекст страницы (страница читает window.__HYDRA_INIT_DATA). */
    private fun pushInitData(activity: Activity, webView: WebView, signed: String) {
        activity.runOnUiThread {
            // Пересчитываем доверие прямо перед отправкой (мы уже на UI-потоке):
            // onPageStarted мог ещё не успеть обновить флаг после редиректа.
            bridge?.refreshTrust()
            // Данные сессии отдаём только доверенному origin.
            if (bridge?.isTrustedOrigin() != true) return@runOnUiThread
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
    private val webView: WebView? = null,
    widgetDataId: String? = null
) {
    private val context: Context = activity.applicationContext
    // Виджет мини-приложения читает данные, которые пишет само мини-приложение
    // (ключ родителя, например weather_app), а standalone-виджет — свой ключ.
    private val widgetPrefsId: String =
        widgetDataId?.takeIf { it.isNotBlank() } ?: app.id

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

    @Volatile
    private var trustedOrigin = false

    /** Recomputes the trusted-origin flag; must run on the UI thread. */
    fun refreshTrust() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            activity.runOnUiThread { refreshTrust() }
            return
        }
        trustedOrigin = computeTrustedOrigin()
    }

    private fun computeTrustedOrigin(): Boolean {
        val url = webView?.url ?: return false
        val parsed = try { java.net.URL(url) } catch (_: Exception) { return false }
        if (!parsed.protocol.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase() ?: return false
        val allowedHost = try { java.net.URL(app.manifest.url).host?.lowercase() } catch (_: Exception) { null }
        if (allowedHost != null && host == allowedHost) return true
        // Trusted Hydra mini-app domains
        val trusted = listOf("hydrachat.online", "vps.cluster.h2onetwork.pro", "h2onetwork.pro")
        return trusted.any { host == it || host.endsWith(".$it") }
    }

    /** Fail-closed on a cold call from the JS thread: the flag is primed on load. */
    internal fun isTrustedOrigin(): Boolean = trustedOrigin

    @JavascriptInterface
    fun getChatId(): String? {
        if (!isTrustedOrigin()) return null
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
        if (!isTrustedOrigin()) return false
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
        if (!isTrustedOrigin()) return ""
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
        if (!isTrustedOrigin()) return false
        val result = postMiniApp("rating", org.json.JSONObject().put("score", score))
        if (result) MiniAppRatingStore.setUserRating(context, app.id, score) // локальный кэш my_rating
        return result
    }

    @JavascriptInterface
    fun reviewApp(text: String): Boolean {
        if (!isTrustedOrigin()) return false
        val result = postMiniApp("review", org.json.JSONObject().put("text", text))
        if (result) MiniAppRatingStore.addReview(context, app.id, text) // локальный кэш отзывов
        return result
    }

    /** Установлен ли элемент для текущего пользователя (user_item: локальные prefs + сервер). */
    @JavascriptInterface
    fun getInstalledState(): Boolean {
        if (!isTrustedOrigin()) return false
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
        if (!isTrustedOrigin()) return ""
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
        if (!isTrustedOrigin()) return "{}"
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
    fun colorScheme(): String {
        if (!isTrustedOrigin()) return "dark"
        return "dark"
    }

    // ---------- Виджет ----------

    @JavascriptInterface
    fun setWidgetData(json: String) {
        if (!isTrustedOrigin()) return
        try {
            val sp = context.getSharedPreferences("miniapp_widget_$widgetPrefsId", Context.MODE_PRIVATE)
            sp.edit().putString("data", json).apply()
        } catch (t: Throwable) {
        }
    }

    @JavascriptInterface
    fun getWidgetData(): String? {
        if (!isTrustedOrigin()) return null
        return try {
            val sp = context.getSharedPreferences("miniapp_widget_$widgetPrefsId", Context.MODE_PRIVATE)
            sp.getString("data", null)
        } catch (t: Throwable) {
            null
        }
    }

    // ---------- MainButton / BackButton ----------

    /**
     * Выполняет действие в UI-потоке только для доверенного origin.
     * Повторная refreshTrust() на UI-потоке защищает от гонки при редиректе.
     */
    private fun onUiIfTrusted(action: () -> Unit) {
        // Захватываем поколение до перехода в UI-поток: если за это время
        // страница сменилась, устаревший вызов не должен повлиять на новую.
        val generation = app.pageGeneration
        activity.runOnUiThread {
            refreshTrust()
            if (app.pageGeneration == generation && isTrustedOrigin()) action()
        }
    }

    @JavascriptInterface
    fun mainButtonSetText(text: String) {
        if (!isTrustedOrigin()) return
        val safe = text.take(MAX_MAIN_BUTTON_TEXT_LENGTH)
        onUiIfTrusted {
            app.mainButtonText = safe
            app.applyMainButtonState()
        }
    }

    @JavascriptInterface
    fun mainButtonShow() {
        if (!isTrustedOrigin()) return
        onUiIfTrusted {
            app.mainButtonVisible = true
            app.applyMainButtonState()
        }
    }

    @JavascriptInterface
    fun mainButtonHide() {
        if (!isTrustedOrigin()) return
        onUiIfTrusted {
            app.mainButtonVisible = false
            app.applyMainButtonState()
        }
    }

    @JavascriptInterface
    fun backButtonShow() {
        if (!isTrustedOrigin()) return
        onUiIfTrusted { app.backInterceptEnabled = true }
    }

    @JavascriptInterface
    fun backButtonHide() {
        if (!isTrustedOrigin()) return
        onUiIfTrusted { app.backInterceptEnabled = false }
    }

    /** JS-обёртка сообщает, есть ли подписчик на событие backButtonClicked. */
    @JavascriptInterface
    fun backButtonSetListener(enabled: Boolean) {
        if (!isTrustedOrigin()) return
        onUiIfTrusted { app.backSubscribed = enabled }
    }

    /**
     * Отправляет нативное событие в JS-страницу (fail-closed по origin, UI-поток).
     * Страница подписана через window.__hydraNativeEvent (hydra-gate.js).
     */
    internal fun dispatchJsEvent(name: String) {
        val wv = webView ?: return
        val jsName = JSONObject.quote(name)
        val domEvent = JSONObject.quote("hydra:$name")
        val js = "(function(){try{" +
            "if(typeof window.__hydraNativeEvent==='function'){window.__hydraNativeEvent($jsName,{});}" +
            "else if(typeof window.dispatchEvent==='function'){window.dispatchEvent(new CustomEvent($domEvent,{detail:{}}));}" +
            "}catch(e){}})();"
        onUiIfTrusted {
            try {
                wv.evaluateJavascript(js, null)
            } catch (_: Exception) {
            }
        }
    }

    // ---------- HapticFeedback ----------

    @JavascriptInterface
    fun hapticImpact(style: String) {
        if (!isTrustedOrigin()) return
        vibrate(50)
    }

    @JavascriptInterface
    fun hapticSelection() {
        if (!isTrustedOrigin()) return
        vibrate(10)
    }

    @JavascriptInterface
    fun hapticNotification(type: String) {
        if (!isTrustedOrigin()) return
        vibrate(100)
    }

    // ---------- CloudStorage ----------

    @JavascriptInterface
    fun cloudStorageGet(key: String): String? {
        if (!isTrustedOrigin()) return null
        return try {
            val sp = context.getSharedPreferences("miniapp_cloud_${app.id}", Context.MODE_PRIVATE)
            sp.getString(key, null)
        } catch (t: Throwable) {
            null
        }
    }

    @JavascriptInterface
    fun cloudStorageSet(key: String, value: String): Boolean {
        if (!isTrustedOrigin()) return false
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
        if (!isTrustedOrigin()) return false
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
        if (!isTrustedOrigin()) return
        activity.runOnUiThread {
            MiniAppHost.close(activity)
        }
    }

    @JavascriptInterface
    fun openLink(url: String) {
        if (!isTrustedOrigin()) return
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
        if (!isTrustedOrigin()) return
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
