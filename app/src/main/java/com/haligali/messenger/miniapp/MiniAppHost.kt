package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.haligali.messenger.R
import com.haligali.messenger.util.AvatarPalette
import com.haligali.messenger.util.AvatarStore
import com.haligali.messenger.util.PressScale
import com.haligali.messenger.util.UiHaptics
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

object MiniAppHost {
    private const val TAG = "miniapp_host"
    private const val TAG_DOCK = "miniapp_dock"

    /**
     * Свёрнутое мини-приложение: полноэкранный контейнер (вместе с живым WebView)
     * отцепляется от Activity и ждёт восстановления, а на экране остаётся
     * компактная плашка в ленте-карусели. В фоне держим до [MAX_MINIMIZED]
     * приложений: шестое вытесняет самое старое, чтобы не съесть память.
     */
    private class MinimizedSession(
        val app: MiniApp,
        var originActivity: Activity?,
        val container: View,
        val containerParams: ViewGroup.LayoutParams?,
        val callback: OnBackPressedCallback,
        var host: Activity,
        var callbackHost: Activity = originActivity!!,
        // Живой снимок экрана приложения (128×128), снятый при сворачивании.
        var preview: Bitmap? = null,
    )

    private const val MAX_MINIMIZED = 5
    private val minimizedSessions = mutableListOf<MinimizedSession>()
    private var activeContainer: View? = null
    private var activeCallback: OnBackPressedCallback? = null
    private var dockView: View? = null
    private var dockHost: Activity? = null

    /** Есть ли свёрнутые мини-приложения (для переноса стрелки «вниз»). */
    fun hasMinimized(): Boolean = minimizedSessions.isNotEmpty()

    /** Текущая Activity, в content которой сейчас лежит окно мини-приложения. */
    private fun hostOf(container: View): Activity? = (container.parent as? View)?.context as? Activity

    fun show(activity: Activity, app: MiniApp, bottomSheet: Boolean = false) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        // Открытие нового мини-приложения закрывает только активный оверлей:
        // Свёрнутые сессии остаются в ленте-карусели.
        closeActiveOnly()
        // Пока открыто новое мини-приложение, лента не должна висеть поверх него;
        // вернём её при закрытии/сворачивании окна.
        detachDock()
        // Если это приложение уже свёрнуто — разворачиваем его же сессию,
        // сохраняя состояние WebView, вместо создания дубля в ленте.
        val existing = minimizedSessions.firstOrNull { it.app.id == app.id }
        if (existing != null) {
            restoreMinimized(existing, activity)
            return
        }

        var callbackHost: Activity = activity
        lateinit var backCallback: OnBackPressedCallback
        val container = FrameLayout(activity)
        container.tag = TAG
        // Полноэкранный оверлей — непрозрачный (не просвечивает экран снизу).
        // Для bottomSheet фон контейнера оставляем прозрачным, чтобы был виден dim/экран сверху.
        container.setBackgroundColor(
            if (bottomSheet) android.graphics.Color.TRANSPARENT
            else activity.getColor(com.haligali.messenger.R.color.chats_bg)
        )

        val column = LinearLayout(activity)
        column.orientation = LinearLayout.VERTICAL
        val colLp = if (bottomSheet) {
            val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.85).toInt()
            )
            lp.gravity = android.view.Gravity.BOTTOM
            lp
        } else {
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        column.layoutParams = colLp
        // Фон контента мини-приложения — непрозрачный, чтобы элементы не накладывались на экран под ним.
        column.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))

        // Шапка в стиле чата: «островки»-капсулы для кнопок/заголовка.
        val header = LinearLayout(activity)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = android.view.Gravity.CENTER_VERTICAL
        val headerPadH = dp(activity, 12)
        val headerPadV = dp(activity, 8)
        header.setPadding(headerPadH, headerPadV, headerPadH, headerPadV)
        // Непрозрачный фон шапки фиксирует вертикальный поток (без наложения на экран под оверлеем).
        header.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))

        // Учитываем системный статус-бар/safe-area, иначе шапка уезжает под иконки.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(header) { v, insets ->
            val top = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars()).top
            v.setPadding(headerPadH, headerPadV + top, headerPadH, headerPadV)
            insets
        }

        val back = ImageButton(activity)
        back.setImageResource(com.haligali.messenger.R.drawable.ic_back)
        // Круглая капсула, как у кнопки «назад» в чате.
        back.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_chat_header_island_circle)
        back.setColorFilter(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        back.contentDescription = activity.getString(com.haligali.messenger.R.string.back)
        back.setPadding(dp(activity, 13), dp(activity, 13), dp(activity, 13), dp(activity, 13))
        back.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        back.elevation = dp(activity, 6).toFloat()
        back.setOnClickListener { closeActive(hostOf(container) ?: activity) }
        val backLp = LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48))
        back.layoutParams = backLp
        header.addView(back)

        // Заголовок в пилюле (bg_chat_title_island) — единый паттерн с чатом.
        val titlePill = LinearLayout(activity)
        titlePill.orientation = LinearLayout.VERTICAL
        titlePill.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
        titlePill.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_chat_title_island)
        titlePill.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
        titlePill.elevation = dp(activity, 6).toFloat()
        val titlePillLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        titlePillLp.setMargins(dp(activity, 8), 0, dp(activity, 8), 0)
        titlePill.layoutParams = titlePillLp

        val title = TextView(activity)
        title.text = app.title
        title.setTextColor(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        title.textSize = 17f
        com.haligali.messenger.util.FontPrefs.applyStyle(title, android.graphics.Typeface.BOLD)
        title.maxLines = 1
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        titlePill.addView(title)
        header.addView(titlePill)

        // Островок действий справа (пилюля), как headerActions в чате.
        val actionsIsland = LinearLayout(activity)
        actionsIsland.orientation = LinearLayout.HORIZONTAL
        actionsIsland.gravity = android.view.Gravity.CENTER_VERTICAL
        actionsIsland.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_chat_header_island)
        actionsIsland.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4))
        actionsIsland.elevation = dp(activity, 6).toFloat()

        val ripple = android.util.TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)

        val copyBtn = ImageButton(activity)
        copyBtn.setImageResource(com.haligali.messenger.R.drawable.ic_link)
        copyBtn.setBackgroundResource(ripple.resourceId)
        copyBtn.setColorFilter(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        copyBtn.contentDescription = activity.getString(com.haligali.messenger.R.string.miniapp_host_copy_link)
        copyBtn.setPadding(dp(activity, 9), dp(activity, 9), dp(activity, 9), dp(activity, 9))
        copyBtn.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        copyBtn.layoutParams = LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44))
        copyBtn.setOnClickListener {
            com.haligali.messenger.util.UiHaptics.tap(copyBtn)
            val url = miniAppShareUrl(app)
            val cm = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Hydra mini app", url))
            android.widget.Toast.makeText(activity, com.haligali.messenger.R.string.miniapp_link_copied, android.widget.Toast.LENGTH_SHORT).show()
        }
        actionsIsland.addView(copyBtn)

        val addBtn = ImageButton(activity)
        addBtn.setImageResource(com.haligali.messenger.R.drawable.ic_plus)
        addBtn.setBackgroundResource(ripple.resourceId)
        addBtn.setColorFilter(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        addBtn.contentDescription = activity.getString(com.haligali.messenger.R.string.miniapp_host_add_to_self)
        addBtn.setPadding(dp(activity, 9), dp(activity, 9), dp(activity, 9), dp(activity, 9))
        addBtn.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        addBtn.setOnClickListener { MiniAppWidgets.addWidgetForMiniApp(hostOf(container) ?: activity, app.id) }
        val addLp = LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44))
        addBtn.layoutParams = addLp
        actionsIsland.addView(addBtn)

        // Кнопка «свернуть»: прячет окно, но оставляет WebView живым и показывает
        // плашку-док, чтобы можно было продолжить пользоваться приложением.
        val minBtn = ImageButton(activity)
        minBtn.setImageResource(com.haligali.messenger.R.drawable.ic_minimize)
        minBtn.setBackgroundResource(ripple.resourceId)
        minBtn.setColorFilter(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        minBtn.contentDescription = activity.getString(com.haligali.messenger.R.string.miniapp_host_minimize)
        minBtn.setPadding(dp(activity, 9), dp(activity, 9), dp(activity, 9), dp(activity, 9))
        minBtn.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        minBtn.setOnClickListener {
            com.haligali.messenger.util.UiHaptics.tap(minBtn)
            minimize(hostOf(container) ?: activity, app, container, backCallback)
        }
        val minLp = LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44))
        minBtn.layoutParams = minLp
        actionsIsland.addView(minBtn)

        val closeBtn = ImageButton(activity)
        closeBtn.setImageResource(com.haligali.messenger.R.drawable.ic_close)
        closeBtn.setBackgroundResource(ripple.resourceId)
        closeBtn.setColorFilter(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        closeBtn.contentDescription = activity.getString(com.haligali.messenger.R.string.close)
        closeBtn.setPadding(dp(activity, 9), dp(activity, 9), dp(activity, 9), dp(activity, 9))
        closeBtn.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        closeBtn.setOnClickListener { closeActive(hostOf(container) ?: activity) }
        val closeLp = LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44))
        closeBtn.layoutParams = closeLp
        actionsIsland.addView(closeBtn)

        header.addView(actionsIsland)
        column.addView(header)

        // Строка рейтинга: отдельный блок под шапкой (без наложения), с собственным фоном.
        val ratingRow = LinearLayout(activity)
        ratingRow.orientation = LinearLayout.HORIZONTAL
        ratingRow.gravity = android.view.Gravity.CENTER_VERTICAL
        ratingRow.setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 12), dp(activity, 8))
        ratingRow.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))

        val ratingText = TextView(activity)
        ratingText.setTextColor(activity.getColor(com.haligali.messenger.R.color.chats_text_secondary))
        ratingText.textSize = 12f
        val ratingLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        ratingLp.marginStart = dp(activity, 4)
        ratingText.layoutParams = ratingLp
        ratingRow.addView(ratingText)

        val rateBtn = TextView(activity)
        rateBtn.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_rate)
        rateBtn.textSize = 12f
        com.haligali.messenger.util.FontPrefs.applyStyle(rateBtn, android.graphics.Typeface.BOLD)
        // Капсула-островок, как у кнопок в шапке.
        rateBtn.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_chat_header_island)
        rateBtn.setTextColor(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        rateBtn.setPadding(dp(activity, 14), dp(activity, 8), dp(activity, 14), dp(activity, 8))
        rateBtn.elevation = dp(activity, 4).toFloat()
        rateBtn.setOnClickListener {
            var selected = 0
            val root = LinearLayout(activity)
            root.orientation = LinearLayout.VERTICAL
            root.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))

            val starsRow = LinearLayout(activity)
            starsRow.orientation = LinearLayout.HORIZONTAL
            starsRow.gravity = android.view.Gravity.CENTER
            val starViews = arrayOfNulls<TextView>(5)
            fun refreshStars() {
                for (i in 0 until 5) {
                    val sv = starViews[i] ?: continue
                    sv.setTextColor(if (i + 1 <= selected) 0xFFFFC107.toInt() else 0xFF555555.toInt())
                }
            }
            for (i in 0 until 5) {
                val star = TextView(activity)
                star.text = "★"
                star.textSize = 24f
                star.setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
                val value = i + 1
                star.setOnClickListener { selected = value; refreshStars() }
                starViews[i] = star
                starsRow.addView(star)
            }
            refreshStars()
            root.addView(starsRow)

            val comment = android.widget.EditText(activity)
            comment.hint = activity.getString(com.haligali.messenger.R.string.miniapp_host_comment_hint)
            comment.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
            val commentLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            commentLp.setMargins(0, dp(activity, 8), 0, 0)
            comment.layoutParams = commentLp
            root.addView(comment)

            val dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(activity)
                .setTitle(activity.getString(com.haligali.messenger.R.string.miniapp_host_dialog_title, app.title))
                .setView(root)
                .setPositiveButton(activity.getString(com.haligali.messenger.R.string.send)) { _, _ ->
                    // Защита от отправки без оценки: без выбранной звёзды не шлём ни рейтинг, ни отзыв.
                    if (selected !in 1..5) return@setPositiveButton
                    val text = comment.text.toString().trim()
                    submitRating(activity, app, selected, ratingText)
                    if (text.isNotEmpty()) {
                        submitReview(activity, app, text)
                    }
                }
                .setNegativeButton(activity.getString(com.haligali.messenger.R.string.cancel), null)
                .create()
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg)
        }
        ratingRow.addView(rateBtn)

        updateRatingUi(activity, ratingText)
        fetchServerRatings(activity, app.id, ratingText)
        column.addView(ratingRow)

        val contentFrame = FrameLayout(activity)
        contentFrame.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        )
        // Фон контентной области, чтобы карточка мини-приложения не просвечивала.
        contentFrame.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))

        val webView = app.createView(activity)
        contentFrame.addView(webView)

        // Индикатор загрузки над веб-представлением. Изначально скрыт.
        val progress = android.widget.ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
        progress.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, dp(activity, 4)
        ).apply { gravity = android.view.Gravity.TOP }
        progress.max = 100
        progress.progress = 0
        progress.visibility = View.GONE
        progress.progressTintList = android.content.res.ColorStateList.valueOf(
            activity.getColor(com.haligali.messenger.R.color.hg_primary)
        )
        contentFrame.addView(progress)

        // Экран ошибки с текстом и кнопкой «Повторить». Изначально скрыт.
        // Шапка (над contentFrame) остаётся видимой в любом состоянии.
        val errorView = android.widget.LinearLayout(activity)
        errorView.orientation = LinearLayout.VERTICAL
        errorView.gravity = android.view.Gravity.CENTER
        errorView.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        )
        errorView.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))
        errorView.visibility = View.GONE

        val errorText = android.widget.TextView(activity)
        errorText.setTextColor(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        errorText.textSize = 16f
        errorText.gravity = android.view.Gravity.CENTER
        errorText.maxLines = 4
        errorText.ellipsize = android.text.TextUtils.TruncateAt.END
        val errorTextLp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        errorTextLp.setMargins(dp(activity, 24), 0, dp(activity, 24), 0)
        errorText.layoutParams = errorTextLp
        errorView.addView(errorText)

        val retryBtn = android.widget.TextView(activity)
        retryBtn.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_retry)
        retryBtn.textSize = 14f
        com.haligali.messenger.util.FontPrefs.applyStyle(retryBtn, android.graphics.Typeface.BOLD)
        retryBtn.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_chat_header_island)
        retryBtn.setTextColor(activity.getColor(com.haligali.messenger.R.color.hg_primary))
        retryBtn.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8))
        retryBtn.gravity = android.view.Gravity.CENTER
        val retryLp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        retryLp.topMargin = dp(activity, 12)
        retryBtn.layoutParams = retryLp
        errorView.addView(retryBtn)

        contentFrame.addView(errorView)
        column.addView(contentFrame)

        val appUrl = (app as? WebMiniApp)?.manifest?.url.orEmpty()
        if (webView is android.webkit.WebView) {
            val wv = webView
            val baseClient = wv.webViewClient
            val baseChrome = wv.webChromeClient
            // Обёртка над клиентом из WebMiniApp: сохраняем защиту от перехода на сторонний origin
            // (shouldOverrideUrlLoading) и добавляем индикацию загрузки/ошибок.
            wv.webViewClient = object : android.webkit.WebViewClient() {
                override fun onPageStarted(view: android.webkit.WebView?, url: String?,
                                           favicon: android.graphics.Bitmap?) {
                    progress.visibility = View.VISIBLE
                    progress.progress = 0
                    errorView.visibility = View.GONE
                    baseClient?.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: android.webkit.WebView?, url: String?) {
                    progress.visibility = View.GONE
                    baseClient?.onPageFinished(view, url)
                }

                override fun onReceivedError(view: android.webkit.WebView?,
                                             request: android.webkit.WebResourceRequest?,
                                             error: android.webkit.WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        showError(activity, progress, errorView, errorText,
                            error?.description?.toString() ?: "", request?.url?.toString())
                    }
                    baseClient?.onReceivedError(view, request, error)
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(view: android.webkit.WebView?, errorCode: Int,
                                             description: String?, failingUrl: String?) {
                    showError(activity, progress, errorView, errorText,
                        description ?: "", failingUrl)
                    baseClient?.onReceivedError(view, errorCode, description, failingUrl)
                }

                @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.P)
                override fun onReceivedHttpError(view: android.webkit.WebView?,
                                                 request: android.webkit.WebResourceRequest?,
                                                 errorResponse: android.webkit.WebResourceResponse?) {
                    if (request?.isForMainFrame == true) {
                        showError(activity, progress, errorView, errorText,
                            "HTTP ${errorResponse?.statusCode ?: -1}", request?.url?.toString())
                    }
                    baseClient?.onReceivedHttpError(view, request, errorResponse)
                }

                override fun shouldOverrideUrlLoading(view: android.webkit.WebView?,
                                                      request: android.webkit.WebResourceRequest?): Boolean {
                    return baseClient?.shouldOverrideUrlLoading(view, request) ?: false
                }

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: android.webkit.WebView?, url: String?): Boolean {
                    return baseClient?.shouldOverrideUrlLoading(view, url) ?: false
                }
            }
            wv.webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onProgressChanged(view: android.webkit.WebView?, newProgress: Int) {
                    progress.progress = newProgress.coerceIn(0, 100)
                    baseChrome?.onProgressChanged(view, newProgress)
                }
            }
            // Загрузка стартует ещё внутри WebMiniApp.createView — покажем индикатор сразу,
            // если страница не взята из кэша моментально.
            progress.visibility = if (wv.progress == 100) View.GONE else View.VISIBLE
        }

        container.addView(column)
        content.addView(container)

        backCallback = object : OnBackPressedCallback(true) {
            // После разворачивания поверх другого экрана закрывать нужно текущий хост,
            // а не исходную Activity, иначе оверлей останется в чужом content.
            override fun handleOnBackPressed() { closeActive(hostOf(container) ?: callbackHost) }
        }
        (activity as? ComponentActivity)?.onBackPressedDispatcher?.addCallback(backCallback)
        container.tag = TAG to backCallback
        activeContainer = container
        activeCallback = backCallback
    }

    /** Прячет окно мини-приложения, сохраняя WebView и добавляя плашку в ленту. */
    private fun minimize(
        activity: Activity,
        app: MiniApp,
        container: View,
        callback: OnBackPressedCallback,
    ) {
        val host = hostOf(container) ?: activity
        val session = MinimizedSession(
            app = app,
            originActivity = host,
            container = container,
            containerParams = container.layoutParams,
            callback = callback,
            host = host,
            callbackHost = host,
        )
        minimizedSessions.add(session)
        // Держим не больше MAX_MINIMIZED сессий: самое старое приложение
        // закрываем вместе с WebView, чтобы освободить память.
        while (minimizedSessions.size > MAX_MINIMIZED) {
            val old = minimizedSessions.removeAt(0)
            old.callback.remove()
            (old.container.parent as? ViewGroup)?.removeView(old.container)
            destroyWebView(old.container)
        }
        callback.remove()
        if (activeContainer === container) {
            activeContainer = null
            activeCallback = null
        }
        detachDock()
        // Снимаем кадр приложения до старта анимации сворачивания, пока WebView
        // ещё на экране. Колбэк асинхронный: если снимок успеет к моменту
        // появления ленты, карточка сразу покажет его.
        capturePreview(host, session)
        container.animate().cancel()
        container.animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .translationY(dp(host, 24).toFloat())
            .setDuration(160)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                (container.parent as? ViewGroup)?.removeView(container)
                container.alpha = 1f
                container.scaleX = 1f
                container.scaleY = 1f
                container.translationY = 0f
                val target = session.host
                if (minimizedSessions.contains(session) && target === host
                    && !host.isFinishing && !host.isDestroyed) {
                    attachDock(host, animate = true)
                }
            }
            .start()
    }

    /** Возвращает свёрнутое приложение на экран без перезагрузки WebView. */
    private fun restoreMinimized(session: MinimizedSession, hostActivity: Activity? = null) {
        if (!minimizedSessions.remove(session)) return
        val fallback = session.originActivity
        var activity = hostActivity ?: dockHost ?: session.host
        if (activity.isFinishing || activity.isDestroyed) {
            activity = if (fallback != null && !fallback.isFinishing && !fallback.isDestroyed) fallback else session.host
        }
        detachDock()
        closeActiveOnly()
        session.callback.remove()
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        // Убираем возможные старые оверлеи, но не трогаем саму сессию.
        for (i in content.childCount - 1 downTo 0) {
            val v = content.getChildAt(i)
            if (v.tag == TAG) content.removeView(v)
        }
        val container = session.container
        (container.parent as? ViewGroup)?.removeView(container)
        container.alpha = 0f
        container.scaleX = 0.96f
        container.scaleY = 0.96f
        container.translationY = dp(activity, 16).toFloat()
        val lp = session.containerParams ?: FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        )
        content.addView(container, lp)
        (activity as? ComponentActivity)?.onBackPressedDispatcher?.addCallback(session.callback)
        session.host = activity
        session.callbackHost = activity
        activeContainer = container
        activeCallback = session.callback
        container.tag = TAG to session.callback
        container.animate().cancel()
        container.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(220)
            .setInterpolator(DecelerateInterpolator())
            .start()
        updateJumpBottom(activity)
    }

    /** Строит (или перестраивает) ленту карточек свёрнутых приложений. */
    private fun attachDock(activity: Activity, animate: Boolean = false) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        detachDock()
        if (minimizedSessions.isEmpty()) return

        val screenW = activity.resources.displayMetrics.widthPixels
        val sideMargin = dp(activity, 12)
        val gap = dp(activity, 8)
        val cardH = dp(activity, 64)
        val pad = dp(activity, 4)
        val maxW = (screenW - sideMargin * 2).coerceAtLeast(dp(activity, 120))
        // На узком экране влезают две карточки; остальные доступны горизонтальным скроллом.
        val cardW = minOf(dp(activity, 164), ((maxW - gap) / 2).coerceAtLeast(dp(activity, 112)))
        val count = minimizedSessions.size
        val totalW = cardW * count + gap * (count - 1)
        val dockW = minOf(totalW, maxW) + pad * 2
        val dockH = cardH + pad * 2

        val dock = HorizontalScrollView(activity)
        dock.tag = TAG_DOCK
        dock.isHorizontalScrollBarEnabled = false
        dock.overScrollMode = View.OVER_SCROLL_NEVER
        dock.clipToPadding = false
        dock.setPadding(pad, pad, pad, pad)

        val row = LinearLayout(activity)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
        )

        for ((index, session) in minimizedSessions.withIndex()) {
            val card = FrameLayout(activity)
            card.background = activity.getDrawable(R.drawable.bg_miniapp_dock_card)
            card.elevation = dp(activity, 8).toFloat()
            card.isClickable = true
            card.contentDescription = session.app.title + " · " +
                activity.getString(R.string.miniapp_host_minimized)
            card.setOnClickListener {
                UiHaptics.tap(card)
                restoreMinimized(session)
            }
            // Долгое нажатие — быстрый способ закрыть карточку, не разворачивая приложение.
            card.setOnLongClickListener {
                UiHaptics.longPress(card)
                dismissSession(session, activity)
                true
            }
            PressScale.attach(card)

            val inner = LinearLayout(activity)
            inner.orientation = LinearLayout.HORIZONTAL
            inner.gravity = Gravity.CENTER_VERTICAL
            inner.setPadding(dp(activity, 8), 0, dp(activity, 4), 0)
            inner.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )

            // Квадрат 46dp: фото приложения, живой снимок экрана или буква-заглушка.
            val art = FrameLayout(activity)
            val artSize = dp(activity, 46)
            art.layoutParams = LinearLayout.LayoutParams(artSize, artSize)

            val photo = ImageView(activity)
            photo.scaleType = ImageView.ScaleType.CENTER_CROP
            photo.background = activity.getDrawable(R.drawable.bg_miniapp_dock_photo)
            photo.clipToOutline = true
            photo.visibility = View.GONE
            art.addView(photo, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))

            val letter = TextView(activity)
            letter.gravity = Gravity.CENTER
            letter.textSize = 18f
            letter.setTextColor(Color.WHITE)
            letter.setTypeface(letter.typeface, Typeface.BOLD)
            letter.background = activity.getDrawable(R.drawable.bg_miniapp_dock_letter)
            letter.backgroundTintList = ColorStateList.valueOf(
                AvatarPalette.colorFor(activity, session.app.id)
            )
            letter.text = session.app.title.trim().take(1).uppercase().ifEmpty { "?" }
            art.addView(letter, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            bindDockArtwork(activity, session, photo, letter)
            inner.addView(art)

            val texts = LinearLayout(activity)
            texts.orientation = LinearLayout.VERTICAL
            val textsLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            textsLp.marginStart = dp(activity, 8)
            // Справа оставляем место под крестик в углу карточки.
            textsLp.marginEnd = dp(activity, 22)
            texts.layoutParams = textsLp

            val title = TextView(activity)
            title.text = session.app.title
            title.setTextColor(activity.getColor(R.color.chats_text_primary))
            title.textSize = 13f
            title.setTypeface(title.typeface, Typeface.BOLD)
            title.maxLines = 1
            title.ellipsize = TextUtils.TruncateAt.END
            texts.addView(title)

            val subtitle = TextView(activity)
            subtitle.text = session.app.subtitle.trim().ifEmpty {
                activity.getString(R.string.miniapp_host_minimized)
            }
            subtitle.setTextColor(activity.getColor(R.color.chats_text_secondary))
            subtitle.textSize = 11f
            subtitle.maxLines = 1
            subtitle.ellipsize = TextUtils.TruncateAt.END
            texts.addView(subtitle)
            inner.addView(texts)
            card.addView(inner)

            val dismiss = ImageButton(activity)
            dismiss.setImageResource(R.drawable.ic_close)
            dismiss.setBackgroundResource(R.drawable.bg_miniapp_dock_close)
            dismiss.setColorFilter(activity.getColor(R.color.hg_text_2))
            dismiss.contentDescription = activity.getString(R.string.close)
            dismiss.setPadding(dp(activity, 7), dp(activity, 7), dp(activity, 7), dp(activity, 7))
            dismiss.scaleType = ImageView.ScaleType.CENTER_INSIDE
            dismiss.elevation = dp(activity, 10).toFloat()
            dismiss.setOnClickListener {
                UiHaptics.tap(dismiss)
                dismissSession(session, activity)
            }
            val dismissSize = dp(activity, 26)
            val dismissLp = FrameLayout.LayoutParams(
                dismissSize, dismissSize, Gravity.TOP or Gravity.END
            )
            dismissLp.topMargin = dp(activity, 3)
            dismissLp.rightMargin = dp(activity, 3)
            card.addView(dismiss, dismissLp)

            val cardLp = LinearLayout.LayoutParams(cardW, cardH)
            if (index < count - 1) cardLp.marginEnd = gap
            row.addView(card, cardLp)
        }

        dock.addView(row)
        val dockLp = FrameLayout.LayoutParams(
            dockW,
            dockH,
            Gravity.BOTTOM or Gravity.END
        )
        // pad уже внутри dock, поэтому внешние отступы уменьшаем на него,
        // чтобы видимая карточка стояла ровно в 12dp от края и на прежней высоте.
        dockLp.setMargins(0, 0, sideMargin - pad, dockBottomMargin(activity) - pad)
        dock.layoutParams = dockLp
        content.addView(dock, dockLp)
        dockView = dock
        dockHost = activity
        for (session in minimizedSessions) {
            session.host = activity
            session.callbackHost = activity
        }
        if (animate) {
            dock.alpha = 0f
            dock.scaleX = 0.9f
            dock.scaleY = 0.9f
            dock.translationY = dp(activity, 16).toFloat()
            dock.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(190)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
        updateJumpBottom(activity)
    }

    /**
     * Подставляет картинку в карточку: кэш каталога → живой снимок экрана →
     * буква-заглушка. Ссылку из каталога докачиваем в фоне и кладём в тот же
     * кэш [AvatarStore], чтобы карточка не мигала при следующем показе.
     */
    private fun bindDockArtwork(
        activity: Activity,
        session: MinimizedSession,
        photo: ImageView,
        letter: TextView,
    ) {
        val ctx = activity.applicationContext
        val cacheKey = session.app.id + "@localhost"
        val cached = AvatarStore.load(ctx, cacheKey)
        if (cached != null) {
            photo.setImageBitmap(cached)
            photo.visibility = View.VISIBLE
            letter.visibility = View.GONE
            return
        }
        val preview = session.preview
        if (preview != null) {
            photo.setImageBitmap(preview)
            photo.visibility = View.VISIBLE
            letter.visibility = View.GONE
        } else {
            photo.visibility = View.GONE
            letter.visibility = View.VISIBLE
        }
        val url = session.app.artworkUrl
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        photo.tag = url
        Thread {
            val bytes = downloadArtwork(url) ?: return@Thread
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@Thread
            AvatarStore.save(ctx, cacheKey, bytes)
            activity.runOnUiThread {
                if (photo.tag != url) return@runOnUiThread
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (!photo.isAttachedToWindow) return@runOnUiThread
                photo.setImageBitmap(bitmap)
                photo.visibility = View.VISIBLE
                letter.visibility = View.GONE
            }
        }.start()
    }

    /** Скачивает картинку приложения (не больше 1 МБ) для карточки в ленте. */
    private fun downloadArtwork(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            conn = connection
            connection.connectTimeout = 7000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = true
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } catch (_: Throwable) {
            return null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Снимает текущий кадр WebView при сворачивании, чтобы в карточке было
     * видно само приложение. PixelCopy работает с аппаратным рендерингом
     * WebView (API 26+); ошибки не критичны — останется фото из каталога или буква.
     */
    private fun capturePreview(activity: Activity, session: MinimizedSession) {
        val window = activity.window ?: return
        val web = findWebView(session.container) ?: return
        if (web.width <= 0 || web.height <= 0) return
        try {
            val loc = IntArray(2)
            web.getLocationInWindow(loc)
            val decor = window.decorView
            val left = loc[0].coerceAtLeast(0)
            val top = loc[1].coerceAtLeast(0)
            val right = (loc[0] + web.width).coerceAtMost(decor.width)
            val bottom = (loc[1] + web.height).coerceAtMost(decor.height)
            if (right - left < 8 || bottom - top < 8) return
            val src = Rect(left, top, right, bottom)
            val raw = Bitmap.createBitmap(src.width(), src.height(), Bitmap.Config.ARGB_8888)
            PixelCopy.request(window, src, raw, { result ->
                if (result == PixelCopy.SUCCESS) {
                    val thumb = squareThumb(raw, 128)
                    raw.recycle()
                    session.preview = thumb
                    // Если лента уже на экране — перестраиваем карточку,
                    // чтобы подставить живой снимок вместо буквы/логотипа.
                    if (minimizedSessions.contains(session)) {
                        val host = dockHost
                        if (host != null && dockView != null
                            && !host.isFinishing && !host.isDestroyed) {
                            attachDock(host, animate = false)
                        }
                    }
                } else {
                    raw.recycle()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (_: Throwable) {
            // Снимок — необязательное улучшение: при любой ошибке остаётся fallback.
        }
    }

    /** Ищет WebView внутри контейнера сессии (он лежит в contentFrame). */
    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findWebView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** Вырезает квадрат по центру снимка и масштабирует в маленькую миниатюру. */
    private fun squareThumb(src: Bitmap, size: Int): Bitmap {
        val side = minOf(src.width, src.height)
        val sx = (src.width - side) / 2
        val sy = (src.height - side) / 2
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, Rect(sx, sy, sx + side, sy + side), Rect(0, 0, size, size), paint)
        return out
    }

    private fun dockBottomMargin(activity: Activity): Int {
        val composerHost = activity.findViewById<View>(com.haligali.messenger.R.id.composerHost)
        var bottom = if (composerHost != null && composerHost.height > 0) {
            composerHost.height + dp(activity, 12)
        } else {
            dp(activity, 104)
        }
        val botBar = activity.findViewById<View>(com.haligali.messenger.R.id.botStartBar)
        if (botBar != null && botBar.visibility == View.VISIBLE && botBar.height > 0) {
            bottom += botBar.height + dp(activity, 8)
        }
        return bottom
    }

    private fun detachDock() {
        dockView?.let { view ->
            view.animate().cancel()
            (view.parent as? ViewGroup)?.removeView(view)
        }
        dockView = null
        val prev = dockHost
        dockHost = null
        if (prev != null) updateJumpBottom(prev)
    }

    private fun dismissSession(session: MinimizedSession, activity: Activity) {
        if (!minimizedSessions.remove(session)) return
        session.callback.remove()
        (session.container.parent as? ViewGroup)?.removeView(session.container)
        destroyWebView(session.container)
        if (minimizedSessions.isEmpty()) {
            detachDock()
        } else {
            attachDock(activity, animate = false)
        }
    }

    /** Закрывает все свёрнутые сессии (используется при полном закрытии хоста). */
    private fun dismissAllMinimized() {
        val sessions = minimizedSessions.toList()
        minimizedSessions.clear()
        for (session in sessions) {
            session.callback.remove()
            (session.container.parent as? ViewGroup)?.removeView(session.container)
            destroyWebView(session.container)
        }
        detachDock()
    }

    /** Закрывает только активный оверлей, не трогая свёрнутые сессии. */
    private fun closeActiveOnly() {
        activeCallback?.remove()
        activeCallback = null
        val container = activeContainer
        activeContainer = null
        if (container != null) {
            (container.parent as? ViewGroup)?.removeView(container)
            destroyWebView(container)
        }
    }

    /** Закрывает активный оверлей и возвращает ленту свёрнутых на текущий экран. */
    private fun closeActive(activity: Activity) {
        closeActiveOnly()
        if (minimizedSessions.isNotEmpty() && !activity.isFinishing && !activity.isDestroyed) {
            attachDock(activity, animate = true)
        } else {
            detachDock()
        }
    }

    /** Двигает стрелку «вниз» влево, пока внизу справа висит лента свёрнутых. */
    @JvmStatic
    fun updateJumpBottom(activity: Activity) {
        val jump = activity.findViewById<View>(com.haligali.messenger.R.id.jumpBottom) ?: return
        val lp = jump.layoutParams as? FrameLayout.LayoutParams ?: return
        val docked = minimizedSessions.isNotEmpty()
        lp.gravity = android.view.Gravity.BOTTOM or
                (if (docked) android.view.Gravity.START else android.view.Gravity.END)
        lp.leftMargin = if (docked) dp(activity, 12) else 0
        lp.rightMargin = if (docked) 0 else dp(activity, 10)
        val composerHost = activity.findViewById<View>(com.haligali.messenger.R.id.composerHost)
        // При открытой ленте стрелка уходит влево и поднимается над лентой,
        // чтобы карусель (до 5 приложений, почти на всю ширину) её не перекрывала.
        lp.bottomMargin = if (docked) {
            dockBottomMargin(activity) + dp(activity, 52)
        } else if (composerHost != null && composerHost.height > 0) {
            composerHost.height + dp(activity, 12)
        } else {
            dp(activity, 96)
        }
        jump.layoutParams = lp
    }

    private fun destroyWebView(root: View) {
        if (root is WebView) {
            try {
                root.stopLoading()
                root.loadUrl("about:blank")
                root.destroy()
            } catch (_: RuntimeException) {}
            return
        }
        if (root is ViewGroup) {
            for (i in root.childCount - 1 downTo 0) destroyWebView(root.getChildAt(i))
        }
    }

    fun onActivityResume(activity: Activity) {
        if (minimizedSessions.isEmpty()) {
            updateJumpBottom(activity)
            return
        }
        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        if (activeContainer != null && activeContainer?.parent === content) {
            updateJumpBottom(activity)
            return
        }
        if (dockHost === activity && dockView?.parent != null) {
            updateJumpBottom(activity)
            return
        }
        attachDock(activity, animate = true)
    }

    fun onActivityDestroyed(activity: Activity) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        if (activeContainer != null && activeContainer?.parent === content) {
            closeActiveOnly()
        }
        if (dockHost === activity) detachDock()
        for (session in minimizedSessions) {
            if (session.originActivity === activity) session.originActivity = null
            if (session.host === activity) session.host = session.originActivity ?: activity
            if (session.container.parent === content) {
                (session.container.parent as? ViewGroup)?.removeView(session.container)
            }
            session.callback.remove()
        }
    }

    fun close(activity: Activity) {
        closeActiveOnly()
        dismissAllMinimized()
        detachDock()
        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        if (content != null) {
            for (i in content.childCount - 1 downTo 0) {
                val v = content.getChildAt(i)
                val tag = v.tag
                if (tag is Pair<*, *> && tag.first == TAG) {
                    (tag.second as? OnBackPressedCallback)?.remove()
                    content.removeView(v)
                } else if (tag == TAG) {
                    content.removeView(v)
                }
            }
        }
    }

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun showError(
        activity: Activity,
        progress: android.widget.ProgressBar,
        errorView: android.widget.LinearLayout,
        errorText: android.widget.TextView,
        description: String,
        failingUrl: String?,
    ) {
        val detail = if (!failingUrl.isNullOrBlank()) "$description ($failingUrl)" else description
        errorText.text = activity.getString(
            com.haligali.messenger.R.string.miniapp_host_load_error, detail
        )
        progress.visibility = View.GONE
        errorView.visibility = View.VISIBLE
    }

    private fun updateRatingUi(activity: Activity, ratingText: TextView) {
        ratingText.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_rating_loading)
    }

    private fun getInitData(activity: Activity, app: MiniApp): String {
        // Нативный хост формирует initData напрямую (без WebView/origin-гейта bridge),
        // чтобы рейтинг/отзыв из меню приложения доходил до сервера с user id.
        return try {
            val userId = com.haligali.messenger.XmppManager.get(activity.applicationContext).ownBareJid() ?: ""
            val authDate = (System.currentTimeMillis() / 1000).toString()
            val queryId = java.util.UUID.randomUUID().toString()
            val params = linkedMapOf(
                "user" to userId,
                "chat" to "",
                "auth_date" to authDate,
                "query_id" to queryId
            )
            params.entries.joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
        } catch (t: Throwable) {
            ""
        }
    }

    private fun fetchServerRatings(activity: Activity, appId: String, ratingText: TextView) {
        Thread {
            try {
                val url = java.net.URL("https://hydrachat.online/api/public/miniapps/$appId/ratings")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = org.json.JSONObject(text)
                    val avg = o.optDouble("avg", -1.0)
                    val count = o.optInt("count", 0)
                    activity.runOnUiThread {
                        ratingText.text = activity.getString(
                            com.haligali.messenger.R.string.miniapp_host_rating_label,
                            if (avg >= 0) String.format("%.1f", avg) else "—",
                            count
                        )
                    }
                } else {
                    activity.runOnUiThread {
                        ratingText.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_rating_error)
                    }
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    ratingText.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_rating_error)
                }
            }
        }.start()
    }

    private fun submitRating(activity: Activity, app: MiniApp, score: Int, ratingText: TextView) {
        Thread {
            try {
                val initData = getInitData(activity, app)
                val url = java.net.URL("https://hydrachat.online/api/public/miniapps/${app.id}/rating")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val body = org.json.JSONObject()
                body.put("initData", initData)
                body.put("score", score)
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code in 200..299) {
                    activity.runOnUiThread {
                        android.widget.Toast.makeText(activity, activity.getString(com.haligali.messenger.R.string.bot_rating_thanks), android.widget.Toast.LENGTH_SHORT).show()
                        fetchServerRatings(activity, app.id, ratingText)
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "submitRating failed", t)
            }
        }.start()
    }

    private fun submitReview(activity: Activity, app: MiniApp, text: String) {
        Thread {
            try {
                val initData = getInitData(activity, app)
                val url = java.net.URL("https://hydrachat.online/api/public/miniapps/${app.id}/review")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val body = org.json.JSONObject()
                body.put("initData", initData)
                body.put("text", text)
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    android.util.Log.w(TAG, "submitReview failed: HTTP $code")
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "submitReview failed", t)
            }
        }.start()
    }

    private fun miniAppShareUrl(app: MiniApp): String {
        val raw = (app as? WebMiniApp)?.manifest?.url?.trim().orEmpty()
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (raw.startsWith("/")) return "https://hydrachat.online" + raw
        if (raw.isNotEmpty()) return "https://hydrachat.online/" + raw
        return "https://hydrachat.online/" + app.id
    }
}
