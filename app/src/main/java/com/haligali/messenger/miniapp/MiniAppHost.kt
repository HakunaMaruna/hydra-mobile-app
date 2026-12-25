package com.haligali.messenger.miniapp

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.ComponentActivity
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView

object MiniAppHost {
    private const val TAG = "miniapp_host"
    private const val TAG_DOCK = "miniapp_dock"

    /**
     * Свёрнутое мини-приложение: полноэкранный контейнер (вместе с живым WebView)
     * отцепляется от Activity и ждёт восстановления, а на экране остаётся
     * компактная плашка-док. В фоне держим только одно такое приложение —
     * второй WebView слишком дорог по памяти, а плашка не должна превращаться
     * в панель задач.
     */
    private class MinimizedSession(
        val app: MiniApp,
        var originActivity: Activity?,
        val container: View,
        val containerParams: ViewGroup.LayoutParams?,
        val callback: OnBackPressedCallback,
        var host: Activity,
        var callbackHost: Activity = originActivity!!,
    )

    private var minimized: MinimizedSession? = null
    private var dockView: View? = null

    /** Текущая Activity, в content которой сейчас лежит окно мини-приложения. */
    private fun hostOf(container: View): Activity? = (container.parent as? View)?.context as? Activity

    fun show(activity: Activity, app: MiniApp, bottomSheet: Boolean = false) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        // Открытие нового мини-приложения закрывает и полноэкранный оверлей,
        // и свёрнутую сессию: в фоне может жить только одно приложение.
        close(activity)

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
        back.setOnClickListener { close(hostOf(container) ?: activity) }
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
        addBtn.setOnClickListener { MiniAppWidgets.addWidget(hostOf(container) ?: activity, app.id) }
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
        closeBtn.setOnClickListener { close(hostOf(container) ?: activity) }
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
            override fun handleOnBackPressed() { close(hostOf(container) ?: callbackHost) }
        }
        (activity as? ComponentActivity)?.onBackPressedDispatcher?.addCallback(backCallback)
        container.tag = TAG to backCallback
    }

    /** Прячет окно мини-приложения, сохраняя WebView и показывая плашку-док. */
    private fun minimize(
        activity: Activity,
        app: MiniApp,
        container: View,
        callback: OnBackPressedCallback,
    ) {
        if (minimized != null) return
        // Окно могло быть развёрнуто поверх другой Activity — берём реальный хост
        // из parent контейнера, чтобы док появился на актуальном экране.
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
        minimized = session
        try { callback.remove() } catch (_: Throwable) {}
        detachDock()
        container.animate().cancel()
        container.animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .translationY(dp(activity, 24).toFloat())
            .setDuration(160L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                if (minimized !== session) return@withEndAction
                (container.parent as? ViewGroup)?.removeView(container)
                container.alpha = 1f
                container.scaleX = 1f
                container.scaleY = 1f
                container.translationY = 0f
                // Если пользователь уже успел уйти на другой экран — onActivityResume
                // подхватит сессию и покажет док уже там.
                val target = session.host
                if (target === host && !host.isFinishing && !host.isDestroyed) {
                    attachDock(host, session)
                }
            }
            .start()
    }

    /** Возвращает свёрнутое приложение на экран без перезагрузки WebView. */
    private fun restoreMinimized(activity: Activity) {
        val session = minimized ?: return
        minimized = null
        detachDock()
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
        container.animate().cancel()
        container.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(220L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** Компактная плашка свёрнутого приложения: тап — развернуть, крестик — закрыть. */
    private fun attachDock(activity: Activity, session: MinimizedSession) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        detachDock()
        val dock = LinearLayout(activity)
        dock.orientation = LinearLayout.HORIZONTAL
        dock.gravity = android.view.Gravity.CENTER_VERTICAL
        dock.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_chat_header_island)
        dock.elevation = dp(activity, 10).toFloat()
        dock.setPadding(dp(activity, 6), 0, dp(activity, 4), 0)
        dock.minimumHeight = dp(activity, 48)
        dock.clipToOutline = true
        val dockLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            dp(activity, 48),
            android.view.Gravity.BOTTOM or android.view.Gravity.END
        )
        // В чате поднимаем плашку над композером (и панелью запуска мини-приложения,
        // если она есть), в остальных экранах — над нижним островом.
        val composerHost = activity.findViewById<View>(com.haligali.messenger.R.id.composerHost)
        var bottomMargin = if (composerHost != null && composerHost.height > 0) {
            composerHost.height + dp(activity, 12)
        } else {
            dp(activity, 104)
        }
        // Над панелью «Открыть приложение», чтобы плашка не перекрывала кнопку запуска.
        val botStartBar = activity.findViewById<View>(com.haligali.messenger.R.id.botStartBar)
        if (botStartBar != null && botStartBar.visibility == View.VISIBLE && botStartBar.height > 0) {
            bottomMargin += botStartBar.height + dp(activity, 8)
        }
        dockLp.setMargins(0, 0, dp(activity, 12), bottomMargin)
        dock.layoutParams = dockLp

        val badge = TextView(activity)
        badge.layoutParams = LinearLayout.LayoutParams(dp(activity, 32), dp(activity, 32))
        badge.gravity = android.view.Gravity.CENTER
        badge.background = activity.getDrawable(com.haligali.messenger.R.drawable.avatar_bg)
        badge.text = session.app.title.trim().take(1).uppercase().ifEmpty { "?" }
        badge.textSize = 13f
        com.haligali.messenger.util.FontPrefs.applyStyle(badge, android.graphics.Typeface.BOLD)
        com.haligali.messenger.util.AvatarPalette.tint(badge, activity, session.app.id)
        dock.addView(badge)

        val label = TextView(activity)
        label.text = session.app.title
        label.setTextColor(activity.getColor(com.haligali.messenger.R.color.chats_text_primary))
        label.textSize = 14f
        com.haligali.messenger.util.FontPrefs.applyStyle(label, android.graphics.Typeface.BOLD)
        label.maxLines = 1
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        label.maxWidth = dp(activity, 150)
        val labelLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        labelLp.setMargins(dp(activity, 8), 0, dp(activity, 6), 0)
        label.layoutParams = labelLp
        dock.addView(label)

        val dismiss = ImageButton(activity)
        dismiss.setImageResource(com.haligali.messenger.R.drawable.ic_close)
        val rippleAttr = android.util.TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, rippleAttr, true)
        dismiss.setBackgroundResource(rippleAttr.resourceId)
        dismiss.setColorFilter(activity.getColor(com.haligali.messenger.R.color.chats_text_secondary))
        dismiss.contentDescription = activity.getString(com.haligali.messenger.R.string.close)
        dismiss.setPadding(dp(activity, 9), dp(activity, 9), dp(activity, 9), dp(activity, 9))
        dismiss.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        dismiss.layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
        dismiss.setOnClickListener {
            com.haligali.messenger.util.UiHaptics.tap(dismiss)
            dismissMinimized()
        }
        dock.addView(dismiss)

        dock.setOnClickListener {
            com.haligali.messenger.util.UiHaptics.tap(dock)
            restoreMinimized(session.host)
        }
        com.haligali.messenger.util.PressScale.attach(dock)
        dock.tag = TAG_DOCK
        dock.alpha = 0f
        dock.scaleX = 0.9f
        dock.scaleY = 0.9f
        dock.translationY = dp(activity, 16).toFloat()
        content.addView(dock)
        dock.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(190L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        dockView = dock
    }

    private fun detachDock() {
        val dock = dockView ?: return
        dock.animate().cancel()
        (dock.parent as? ViewGroup)?.removeView(dock)
        dockView = null
    }

    private fun dismissMinimized() {
        val session = minimized ?: return
        minimized = null
        detachDock()
        try { session.callback.remove() } catch (_: Throwable) {}
        destroyWebView(session.container)
    }

    /** Освобождает WebView сессии, чтобы не держать память после закрытия. */
    private fun destroyWebView(root: View) {
        if (root is WebView) {
            try {
                root.stopLoading()
                root.loadUrl("about:blank")
                root.destroy()
            } catch (_: Throwable) {}
            return
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) destroyWebView(root.getChildAt(i))
        }
    }

    /** Вызывается из BaseActivity.onResume: переносит док на активный экран. */
    fun onActivityResume(activity: Activity) {
        val session = minimized ?: return
        if (session.host === activity && dockView?.parent != null) return
        // Во время анимации сворачивания док ещё не создан — его покажет withEndAction.
        if (dockView == null && session.host === activity) return
        session.host = activity
        attachDock(activity, session)
    }

    /**
     * Вызывается из BaseActivity.onDestroy. Свёрнутое приложение переживает уход
     * с исходного экрана (например, back из чата в список чатов): WebView остаётся
     * живым, а onActivityResume следующей активити заново покажет док. Док с умирающей
     * активити снимаем, чтобы не держать ссылку на её window.
     */
    fun onActivityDestroyed(activity: Activity) {
        val session = minimized ?: return
        if (session.originActivity === activity) session.originActivity = null
        if (session.host === activity) {
            detachDock()
        }
        val parent = session.container.parent
        if (parent is ViewGroup && parent === activity.findViewById<View>(android.R.id.content)) {
            parent.removeView(session.container)
        }
        try { session.callback.remove() } catch (_: Throwable) {}
    }

    fun close(activity: Activity) {
        // Закрытие любого окна мини-приложения сбрасывает и свёрнутую сессию:
        // в фоне может оставаться максимум одно приложение.
        if (minimized != null) {
            dismissMinimized()
        }
        detachDock()
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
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
        return "https://hydrachat.online/app/" + app.id
    }
}
