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
import com.haligali.messenger.util.AvatarPalette
import com.haligali.messenger.util.PressScale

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
    )

    private const val MAX_MINIMIZED = 5
    private const val TAG_MAIN_BAR = "hg_main_button_bar"
    private const val TAG_MAIN_BUTTON = "hg_main_button"
    private val minimizedSessions = mutableListOf<MinimizedSession>()
    private var activeContainer: View? = null
    private var activeCallback: OnBackPressedCallback? = null
    private var activeApp: MiniApp? = null
    private var dockView: View? = null
    private var dockHost: Activity? = null

    /** Есть ли свёрнутые мини-приложения (для переноса стрелки «вниз»). */
    fun hasMinimized(): Boolean = minimizedSessions.isNotEmpty()

    /** Текущая Activity, в content которой сейчас лежит окно мини-приложения. */
    private fun hostOf(container: View): Activity? = (container.parent as? View)?.context as? Activity

    /**
     * Прячем нижний остров Activity, пока поверх открыт мини-апп: иначе он
     * рисуется поверх нативной MainButton-панели и перехватывает тапы.
     * Исходную видимость запоминаем, чтобы вернуть её при сворачивании/закрытии.
     */
    private fun setHostIslandHidden(activity: Activity?, hidden: Boolean) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        val island = activity.findViewById<View>(com.haligali.messenger.R.id.islandRoot) ?: return
        val key = com.haligali.messenger.R.id.islandRoot
        if (hidden) {
            if (island.getTag(key) == null) island.setTag(key, island.visibility)
            island.visibility = View.GONE
        } else {
            val previous = island.getTag(key) as? Int
            if (previous != null) {
                island.visibility = previous
                island.setTag(key, null)
            }
        }
    }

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
        // Шапочный back ведёт себя как системный: сначала отдаём событие в JS,
        // если мини-приложение включило перехват (backButtonShow) и подписано.
        back.setOnClickListener { handleBack(app, container, activity) }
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
            var sendButton: android.widget.Button? = null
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
                // Кнопка «Отправить» активна только после выбора хотя бы одной звезды.
                sendButton?.isEnabled = selected in 1..5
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
            sendButton = dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            sendButton?.isEnabled = false
        }
        ratingRow.addView(rateBtn)

        updateRatingUi(activity, app, ratingText)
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

        // Нативная нижняя кнопка MainButton (Telegram WebApp-паттерн):
        // показывается/прячется и меняет текст по вызовам из JS-моста.
        val mainButtonBar = FrameLayout(activity)
        mainButtonBar.tag = TAG_MAIN_BAR
        mainButtonBar.visibility = View.GONE
        // Фон как у контента, чтобы кнопка не накладывалась на страницу.
        mainButtonBar.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))
        val mainPadH = dp(activity, 16)
        val mainPadV = dp(activity, 8)
        mainButtonBar.setPadding(mainPadH, mainPadV, mainPadH, mainPadV)
        // Учитываем системную навигацию, иначе кнопка уезжает под жестовую полоску.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(mainButtonBar) { v, insets ->
            val navBottom = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars()
            ).bottom
            v.setPadding(mainPadH, mainPadV, mainPadH, mainPadV + navBottom)
            insets
        }
        val mainButton = android.widget.Button(activity)
        mainButton.tag = TAG_MAIN_BUTTON
        mainButton.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_btn_primary)
        mainButton.setTextColor(
            activity.getColor(com.haligali.messenger.R.color.hg_on_primary_container)
        )
        mainButton.textSize = 15f
        com.haligali.messenger.util.FontPrefs.applyStyle(
            mainButton, android.graphics.Typeface.BOLD
        )
        mainButton.setAllCaps(false)
        mainButton.maxLines = 1
        mainButton.ellipsize = android.text.TextUtils.TruncateAt.END
        mainButton.gravity = android.view.Gravity.CENTER
        mainButton.setPadding(dp(activity, 16), 0, dp(activity, 16), 0)
        mainButton.stateListAnimator = null
        mainButton.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(activity, 52)
        )
        val webApp = app as? WebMiniApp
        mainButton.setOnClickListener {
            com.haligali.messenger.util.UiHaptics.tap(mainButton)
            webApp?.dispatchMainButtonClick()
        }
        mainButtonBar.addView(mainButton)
        column.addView(
            mainButtonBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        // Chrome не захватывает Activity: только bar/button, которые отцепляются
        // при сворачивании/уничтожении и переатачиваются при восстановлении.
        attachMainButtonChrome(webApp, mainButtonBar, mainButton)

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
        setHostIslandHidden(activity, true)

        backCallback = object : OnBackPressedCallback(true) {
            // После разворачивания поверх другого экрана закрывать нужно текущий хост,
            // а не исходную Activity, иначе оверлей останется в чужом content.
            override fun handleOnBackPressed() { handleBack(app, container, callbackHost) }
        }
        (activity as? ComponentActivity)?.onBackPressedDispatcher?.addCallback(backCallback)
        container.tag = TAG to backCallback
        activeContainer = container
        activeCallback = backCallback
        activeApp = app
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
        // Остров снова виден, пока мини-апп свёрнут.
        setHostIslandHidden(host, false)
        // Свёрнутая сессия не должна держать chrome/Activity через ссылки:
        // при восстановлении chrome будет создан заново по bar/button контейнера.
        (app as? WebMiniApp)?.attachChrome(null)
        // Держим не больше MAX_MINIMIZED сессий: самое старое приложение
        // закрываем вместе с WebView, чтобы освободить память.
        while (minimizedSessions.size > MAX_MINIMIZED) {
            val old = minimizedSessions.removeAt(0)
            (old.app as? WebMiniApp)?.attachChrome(null)
            old.callback.remove()
            (old.container.parent as? ViewGroup)?.removeView(old.container)
            destroyWebView(old.container)
        }
        callback.remove()
        if (activeContainer === container) {
            activeContainer = null
            activeCallback = null
            activeApp = null
        }
        detachDock()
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
        activeApp = session.app
        setHostIslandHidden(activity, true)
        val restoredBar = container.findViewWithTag<FrameLayout>(TAG_MAIN_BAR)
        val restoredButton = container.findViewWithTag<android.widget.Button>(TAG_MAIN_BUTTON)
        if (restoredBar != null && restoredButton != null) {
            attachMainButtonChrome(session.app as? WebMiniApp, restoredBar, restoredButton)
        }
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

    /** Строит (или перестраивает) компактный «стек» круглых плашек свёрнутых приложений. */
    private fun attachDock(activity: Activity, animate: Boolean = false) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        detachDock()
        if (minimizedSessions.isEmpty()) return
        val size = dp(activity, 44)
        val stride = dp(activity, 34)
        val count = minimizedSessions.size
        val totalW = size + stride * (count - 1)

        // Прозрачный контейнер без «полосы»: только круглые плашки, наложенные
        // друг на друга веером, как стопка чат-хедов. Правые (более новые) выше по z.
        val dock = FrameLayout(activity)
        dock.tag = TAG_DOCK
        dock.clipChildren = false
        dock.clipToPadding = false

        for ((index, session) in minimizedSessions.withIndex()) {
            val wrap = FrameLayout(activity)
            wrap.clipChildren = false

            val bubble = FrameLayout(activity)
            bubble.background = activity.getDrawable(com.haligali.messenger.R.drawable.bg_miniapp_dock_bubble)
            bubble.elevation = dp(activity, 6).toFloat()
            bubble.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2))
            bubble.isClickable = true
            bubble.contentDescription = session.app.title
            bubble.setOnClickListener {
                com.haligali.messenger.util.UiHaptics.tap(bubble)
                restoreMinimized(session)
            }
            // Долгое нажатие — быстрый способ закрыть плашку, не разворачивая приложение.
            bubble.setOnLongClickListener {
                com.haligali.messenger.util.UiHaptics.longPress(bubble)
                dismissSession(session, activity)
                true
            }
            PressScale.attach(bubble)

            val badge = TextView(activity)
            badge.gravity = android.view.Gravity.CENTER
            badge.background = activity.getDrawable(com.haligali.messenger.R.drawable.avatar_bg)
            badge.text = session.app.title.trim().take(1).uppercase().ifEmpty { "?" }
            badge.textSize = 16f
            badge.setTextColor(0xFFFFFFFF.toInt())
            badge.setTypeface(badge.typeface, android.graphics.Typeface.BOLD)
            AvatarPalette.tint(badge, activity, session.app.id)
            bubble.addView(badge, FrameLayout.LayoutParams(
                dp(activity, 40), dp(activity, 40), android.view.Gravity.CENTER
            ))
            wrap.addView(bubble, FrameLayout.LayoutParams(size, size))

            val dismiss = ImageButton(activity)
            dismiss.setImageResource(com.haligali.messenger.R.drawable.ic_close)
            dismiss.setBackgroundResource(com.haligali.messenger.R.drawable.bg_miniapp_dock_close)
            dismiss.setColorFilter(activity.getColor(com.haligali.messenger.R.color.hg_text_2))
            dismiss.contentDescription = activity.getString(com.haligali.messenger.R.string.close)
            dismiss.setPadding(dp(activity, 5), dp(activity, 5), dp(activity, 5), dp(activity, 5))
            dismiss.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            dismiss.elevation = dp(activity, 8).toFloat()
            dismiss.setOnClickListener {
                com.haligali.messenger.util.UiHaptics.tap(dismiss)
                dismissSession(session, activity)
            }
            wrap.addView(dismiss, FrameLayout.LayoutParams(
                dp(activity, 22), dp(activity, 22),
                android.view.Gravity.TOP or android.view.Gravity.START
            ))

            val lp = FrameLayout.LayoutParams(size, size)
            lp.leftMargin = index * stride
            dock.addView(wrap, lp)
        }

        val dockLp = FrameLayout.LayoutParams(
            totalW,
            size,
            android.view.Gravity.BOTTOM or android.view.Gravity.END
        )
        dockLp.setMargins(0, 0, dp(activity, 12), dockBottomMargin(activity))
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
        (session.app as? WebMiniApp)?.attachChrome(null)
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
            (session.app as? WebMiniApp)?.attachChrome(null)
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
        val host = container?.let { hostOf(it) }
        val app = activeApp
        activeApp = null
        (app as? WebMiniApp)?.attachChrome(null)
        if (container != null) {
            (container.parent as? ViewGroup)?.removeView(container)
            destroyWebView(container)
        }
        setHostIslandHidden(host, false)
    }

    /** Back: JS-перехват (если включён и есть подписчик) либо обычное закрытие. */
    private fun handleBack(app: MiniApp, container: View, fallback: Activity) {
        val host = hostOf(container) ?: fallback
        // Колбэк мог пережить пересоздание Activity: не шлём событие в мёртвый
        // WebView и не пытаемся вешать док на завершающийся экран.
        if (host.isFinishing || host.isDestroyed) {
            closeActiveOnly()
            return
        }
        val webApp = app as? WebMiniApp
        if (webApp != null && webApp.handleBackPressed()) return
        closeActive(host)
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
        // Кнопка «к первому непрочитанному» стоит над стрелкой «вниз»,
        // чтобы они не перекрывали друг друга.
        val unread = activity.findViewById<View>(com.haligali.messenger.R.id.unreadJump)
        val ulp = unread?.layoutParams as? FrameLayout.LayoutParams
        if (unread != null && ulp != null) {
            ulp.gravity = lp.gravity
            ulp.leftMargin = lp.leftMargin
            ulp.rightMargin = lp.rightMargin
            ulp.bottomMargin = lp.bottomMargin +
                    if (jump.visibility == View.VISIBLE) dp(activity, 48) else 0
            unread.layoutParams = ulp
        }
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
            val host = activeContainer?.let { hostOf(it) }
            closeActiveOnly()
            setHostIslandHidden(host, false)
        }
        if (dockHost === activity) detachDock()
        val it = minimizedSessions.iterator()
        while (it.hasNext()) {
            val session = it.next()
            // Исходный экран закрыт: свёрнутый WebView больше некому показать,
            // а контейнер/контекст уничтоженной Activity нельзя держать в статике.
            if (session.originActivity === activity || session.originActivity == null) {
                it.remove()
                (session.app as? WebMiniApp)?.attachChrome(null)
                session.callback.remove()
                (session.container.parent as? ViewGroup)?.removeView(session.container)
                destroyWebView(session.container)
                continue
            }
            if (session.host === activity) session.host = session.originActivity ?: session.host
            if (session.container.parent === content) {
                (session.container.parent as? ViewGroup)?.removeView(session.container)
                session.callback.remove()
                (session.app as? WebMiniApp)?.attachChrome(null)
            }
        }
        if (minimizedSessions.isEmpty()) detachDock()
    }

    fun close(activity: Activity) {
        closeActiveOnly()
        dismissAllMinimized()
        detachDock()
        setHostIslandHidden(activity, false)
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

    /** Привязывает нативную кнопку к WebMiniApp без захвата Activity в chrome. */
    private fun attachMainButtonChrome(
        webApp: WebMiniApp?,
        bar: FrameLayout,
        button: android.widget.Button,
    ) {
        if (webApp == null) return
        webApp.attachChrome(object : MiniAppChrome {
            override fun applyMainButton(visible: Boolean, text: String) {
                if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                    bar.post { applyMainButton(visible, text) }
                    return
                }
                bar.visibility = if (visible) View.VISIBLE else View.GONE
                button.text = text.ifBlank {
                    button.context.getString(com.haligali.messenger.R.string.record_resume)
                }
            }
        })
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

    private fun updateRatingUi(activity: Activity, app: MiniApp, ratingText: TextView) {
        // Показываем рейтинг из манифеста каталога сразу, без мигания «Загрузка…»,
        // чтобы строка в шапке мини-аппа совпадала с карточкой каталога.
        val manifest = (app as? WebMiniApp)?.manifest
        if (manifest != null && manifest.ratingCount > 0 && manifest.ratingAvg >= 0) {
            ratingText.text = formatRatingLabel(activity, manifest.ratingAvg, manifest.ratingCount)
        } else {
            ratingText.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_rating_loading)
        }
    }

    private fun formatRatingLabel(activity: Activity, avg: Double, count: Int): CharSequence {
        return activity.resources.getQuantityString(
            com.haligali.messenger.R.plurals.miniapp_host_rating_label,
            count,
            String.format(java.util.Locale.US, "%.1f", avg),
            count
        )
    }

    private fun fetchServerRatings(activity: Activity, appId: String, ratingText: TextView) {
        // Рейтинг берём из того же каталога /api/v1/catalog/{id}, что и карточка,
        // а не из устаревшего публичного счётчика (там мог быть другой срез данных).
        CatalogApi.fetchDetail(activity.applicationContext, appId) { detail ->
            val item = detail?.item
            if (item != null) {
                if (item.ratingCount > 0 && item.ratingAvg >= 0) {
                    ratingText.text = formatRatingLabel(activity, item.ratingAvg, item.ratingCount)
                } else {
                    ratingText.text = activity.getString(com.haligali.messenger.R.string.bot_no_ratings)
                }
            } else if (ratingText.text == activity.getString(
                    com.haligali.messenger.R.string.miniapp_host_rating_loading)) {
                ratingText.text = activity.getString(com.haligali.messenger.R.string.miniapp_host_rating_error)
            }
        }
    }

    private fun submitRating(activity: Activity, app: MiniApp, score: Int, ratingText: TextView) {
        CatalogApi.setRating(activity.applicationContext, app.id, score) { ok, _, _ ->
            if (ok) {
                MiniAppRatingStore.setUserRating(activity.applicationContext, app.id, score)
                android.widget.Toast.makeText(
                    activity,
                    activity.getString(com.haligali.messenger.R.string.bot_rating_thanks),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                fetchServerRatings(activity, app.id, ratingText)
            } else {
                android.util.Log.w(TAG, "submitRating failed")
            }
        }
    }

    private fun submitReview(activity: Activity, app: MiniApp, text: String) {
        // Отзыв уходит в те же комментарии каталога, что видны в карточке.
        CatalogApi.addComment(activity.applicationContext, app.id, text, 0) { ok, _ ->
            if (!ok) android.util.Log.w(TAG, "submitReview failed")
        }
    }

    private fun miniAppShareUrl(app: MiniApp): String {
        val raw = (app as? WebMiniApp)?.manifest?.url?.trim().orEmpty()
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        if (raw.startsWith("/")) return "https://hydrachat.online" + raw
        if (raw.isNotEmpty()) return "https://hydrachat.online/" + raw
        return "https://hydrachat.online/" + app.id
    }
}
