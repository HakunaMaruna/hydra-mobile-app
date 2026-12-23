package com.haligali.messenger.miniapp

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import com.haligali.messenger.R

/**
 * Управляет рядом виджетов мини-приложений под поиском.
 *
 * Возможности:
 * - 2 виджета на экране, остальные прокручиваются;
 * - долгий тап включает режим редактирования: виджеты трясутся,
 *   в углу появляется красный крестик для удаления;
 * - кнопка "+" в той же строке добавляет другие доступные виджеты;
 * - периодическое автообновление виджетов.
 */
object MiniAppWidgets {
    private const val PREFS = "miniapp_widgets"

    private fun prefsName(activity: Activity): String {
        val user = try { com.haligali.messenger.XmppManager.get(activity).ownLocalpart() } catch (t: Throwable) { "" }
        return if (user.isNotEmpty()) "${PREFS}_$user" else PREFS
    }
    private const val KEY_VISIBLE = "visible"
    private const val KEY_HIDDEN = "hidden"
    // Компактные прямоугольные карточки: ~3 виджета в ряд, высота на ~33% меньше прежней.
    private const val WIDGET_WIDTH_DP = 96
    private const val WIDGET_HEIGHT_DP = 64
    private const val WIDGET_MARGIN_DP = 6
    // Кнопки управления виджетами — 48dp, чтобы цель касания была комфортной (a11y).
    private const val BTN_SIZE_DP = 48
    private const val REFRESH_MS = 5 * 60 * 1000L

    private val defaultVisible = listOf("weather_app", "currency_app")

    private var editMode = false
    private val visibleIds = mutableListOf<String>()
    private val containers = mutableListOf<FrameLayout>()
    private val animators = mutableListOf<ObjectAnimator>()

    private var activityRef: Activity? = null
    private var rowRef: LinearLayout? = null

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshAll()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    fun populate(activity: Activity, row: LinearLayout?) {
        // Тяжёлые операции (WorkManager/сетевой каталог) — только при первом bind,
        // иначе клик по "скрыть/добавить" может блокировать UI.
        if (rowRef == null) {
            try { scheduleWidgetRefresh(activity) } catch (t: Throwable) {}
            try { MiniAppRegistry.refreshCatalog(activity) } catch (t: Throwable) {}
        }
        activityRef = activity
        rowRef = row
        // Обновляем прозрачность верхнего бара в зависимости от скрытия виджетов.
        try {
            val topOverlay = activity.findViewById<android.view.View>(
                activity.resources.getIdentifier("chatsTopOverlay", "id", activity.packageName)
            )
            val hidden = isHidden(activity)
            if (topOverlay != null) {
                topOverlay.setBackgroundColor(
                    if (hidden) android.graphics.Color.TRANSPARENT
                    else activity.getColor(com.haligali.messenger.R.color.chats_bg)
                )
            }
        } catch (t: Throwable) {}

        if (row == null) return

        // Если виджеты скрыты — показываем только кнопку «показать».
        if (isHidden(activity)) {
            val hsv = row.parent as? android.widget.HorizontalScrollView
            hsv?.visibility = android.view.View.VISIBLE
            row.removeAllViews()
            containers.clear()
            val showBtn = ImageButton(activity)
            showBtn.setImageResource(com.haligali.messenger.R.drawable.ic_eye)
            showBtn.background = null
            // Цвет иконки из темы HG Aurora — корректно выглядит и в светлой, и в тёмной теме.
            showBtn.setColorFilter(activity.getColor(R.color.chats_text_primary))
            val showParams = LinearLayout.LayoutParams(dp(activity, BTN_SIZE_DP), dp(activity, BTN_SIZE_DP))
            showParams.setMargins(dp(activity, 4), 0, dp(activity, 4), 0)
            showParams.gravity = android.view.Gravity.CENTER_VERTICAL
            showBtn.layoutParams = showParams
            showBtn.contentDescription = activity.getString(R.string.miniapp_widgets_show)
            showBtn.setOnClickListener { setHidden(activity, false) }
            row.addView(showBtn)
            return
        }
        val hsv = row.parent as? android.widget.HorizontalScrollView
        hsv?.visibility = android.view.View.VISIBLE

        stopShake()
        row.removeAllViews()
        containers.clear()

        loadVisible(activity)

        for (id in visibleIds) {
            val app = MiniAppRegistry.byId(id) ?: continue
            val widget = app.createWidget(activity)

            val container = FrameLayout(activity)
            val widthPx = dp(activity, WIDGET_WIDTH_DP)
            val heightPx = dp(activity, WIDGET_HEIGHT_DP)
            val marginPx = dp(activity, WIDGET_MARGIN_DP)
            val params = LinearLayout.LayoutParams(widthPx, heightPx)
            params.setMargins(0, 0, marginPx, 0)
            container.layoutParams = params

            // Контент виджета не должен перехватывать тапы: открытие/удаление обрабатывает контейнер.
            widget.isClickable = false
            widget.isLongClickable = false
            container.addView(widget)

            // Прозрачный overlay для надёжного клика/долгого тапа поверх содержимого виджета.
            val touch = android.view.View(activity)
            touch.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            touch.isClickable = true
            touch.isLongClickable = true
            touch.setOnClickListener {
                if (editMode) exitEditMode() else app.open(activity)
            }
            touch.setOnLongClickListener {
                enterEditMode()
                true
            }
            container.addView(touch)

            // Красный крестик удаления: тонкий, в круге, в правом верхнем углу.
            val close = ImageButton(activity)
            close.setImageResource(R.drawable.ic_close)
            close.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            close.setPadding(dp(activity, 5), dp(activity, 5), dp(activity, 5), dp(activity, 5))
            close.setColorFilter(android.graphics.Color.WHITE)
            val closeBg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.parseColor("#E53935"))
            }
            close.background = closeBg
            close.contentDescription = activity.getString(R.string.miniapp_widgets_remove)
            close.visibility = if (editMode) android.view.View.VISIBLE else android.view.View.GONE
            val closeSize = dp(activity, 24)
            val closeParams = FrameLayout.LayoutParams(closeSize, closeSize)
            closeParams.gravity = android.view.Gravity.TOP or android.view.Gravity.END
            closeParams.setMargins(0, dp(activity, 2), dp(activity, 2), 0)
            close.layoutParams = closeParams
            close.elevation = dp(activity, 4).toFloat()
            close.setOnClickListener { confirmRemove(activity, id, app.title) }
            container.addView(close)

            container.isLongClickable = true
            container.setOnLongClickListener {
                enterEditMode()
                true
            }

            if (editMode) startShake(container)

            containers.add(container)
            row.addView(container)
            // Анимация появления виджета. При reduced motion — без анимации, мгновенно.
            if (ValueAnimator.areAnimatorsEnabled()) {
                container.alpha = 0f
                container.scaleX = 0.8f
                container.scaleY = 0.8f
                container.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(260)
                    .setInterpolator(OvershootInterpolator())
                    .start()
            } else {
                container.alpha = 1f
                container.scaleX = 1f
                container.scaleY = 1f
            }
        }

        // Кнопка "скрыть виджеты" (значок без блока).
        val hideBtn = ImageButton(activity)
        hideBtn.setImageResource(com.haligali.messenger.R.drawable.ic_eye)
        hideBtn.background = null
        hideBtn.setColorFilter(activity.getColor(R.color.chats_text_primary))
        val hideParams = LinearLayout.LayoutParams(dp(activity, BTN_SIZE_DP), dp(activity, BTN_SIZE_DP))
        hideParams.setMargins(dp(activity, 8), 0, 0, 0)
        hideParams.gravity = android.view.Gravity.CENTER_VERTICAL
        hideBtn.layoutParams = hideParams
        hideBtn.contentDescription = activity.getString(R.string.miniapp_widgets_hide)
        hideBtn.setOnClickListener {
            setHidden(activity, true)
        }
        row.addView(hideBtn)

        // Кнопка "+" в той же строке для добавления других виджетов.
        val plus = ImageButton(activity)
        plus.setImageResource(com.haligali.messenger.R.drawable.ic_plus)
        plus.background = null
        plus.setColorFilter(activity.getColor(R.color.chats_text_primary))
        val plusParams = LinearLayout.LayoutParams(dp(activity, BTN_SIZE_DP), dp(activity, BTN_SIZE_DP))
        plusParams.setMargins(dp(activity, 8), 0, 0, 0)
        plusParams.gravity = android.view.Gravity.CENTER_VERTICAL
        plus.layoutParams = plusParams
        plus.contentDescription = activity.getString(R.string.miniapp_widgets_add)
        plus.setOnClickListener {
            exitEditMode()
            showAddDialog(activity)
        }
        row.addView(plus)

        if (!editMode) startAutoRefresh()
    }

    fun isHidden(activity: Activity): Boolean {
        return activity.getSharedPreferences(prefsName(activity), android.content.Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDDEN, false)
    }

    fun setHidden(activity: Activity, hidden: Boolean) {
        activity.getSharedPreferences(prefsName(activity), android.content.Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HIDDEN, hidden).apply()
        populate(activity, rowRef)
    }

    private fun loadVisible(activity: Activity) {
        visibleIds.clear()
        val raw = activity.getSharedPreferences(prefsName(activity), android.content.Context.MODE_PRIVATE)
            .getString(KEY_VISIBLE, defaultVisible.joinToString(","))
        raw?.split(",")?.forEach { id ->
            var v = id.trim()
            // Миграция старого id "weather" -> "weather_app".
            if (v == "weather") v = "weather_app"
            if (v.isNotEmpty()) visibleIds.add(v)
        }
        if (visibleIds.isEmpty()) visibleIds.addAll(defaultVisible)
    }

    private fun saveVisible(activity: Activity) {
        activity.getSharedPreferences(prefsName(activity), android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY_VISIBLE, visibleIds.joinToString(",")).apply()
    }

    /** Проверяет, добавлен ли виджет мини-приложения на главный экран. */
    fun isWidgetVisible(activity: Activity, id: String): Boolean {
        loadVisible(activity)
        return visibleIds.contains(id)
    }

    /** Убирает виджет мини-приложения с главного экрана. */
    fun removeWidget(activity: Activity, id: String) {
        loadVisible(activity)
        visibleIds.remove(id)
        saveVisible(activity)
        Toast.makeText(activity, activity.getString(R.string.miniapp_widget_removed), Toast.LENGTH_SHORT).show()
    }

    /**
     * Убирает виджет с главного экрана без тоста. Нужен там, где своё сообщение
     * уже показано (например, при удалении приложения: «Приложение удалено»),
     * чтобы не было двух всплывающих подсказок подряд.
     */
    fun removeWidgetQuietly(activity: Activity, id: String) {
        loadVisible(activity)
        if (visibleIds.remove(id)) saveVisible(activity)
    }

    /** Добавляет виджет мини-приложения на главный экран («добавить к себе»). */
    fun addWidget(activity: Activity, id: String) {
        loadVisible(activity)
        if (!visibleIds.contains(id)) {
            visibleIds.add(id)
            saveVisible(activity)
        }
        Toast.makeText(activity, activity.getString(R.string.miniapp_widget_added), Toast.LENGTH_SHORT).show()
        populate(activity, rowRef)
    }

    private fun removeWidget(id: String) {
        val activity = activityRef ?: return
        visibleIds.remove(id)
        saveVisible(activity)
        exitEditMode()
        populate(activity, rowRef)
    }

    private fun confirmRemove(activity: Activity, id: String, title: String) {
        val dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(activity)
            .setTitle(activity.getString(R.string.miniapp_widgets_remove_title))
            .setMessage(activity.getString(R.string.miniapp_widgets_remove_message, title))
            .setNegativeButton(activity.getString(R.string.cancel), null)
            .setPositiveButton(activity.getString(R.string.miniapp_widgets_remove_confirm)) { _, _ ->
                removeWidget(id)
            }
            .create()
        dlg.show()
        // Горизонтальное расположение по умолчанию; выделяем "Удалить" красным.
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(android.graphics.Color.parseColor("#E53935"))
        dlg.getButton(android.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(activity.getColor(R.color.text_secondary))
    }

    private fun enterEditMode() {
        editMode = true
        containers.forEach { c ->
            val close = findClose(c)
            close?.visibility = android.view.View.VISIBLE
            startShake(c)
        }
    }

    private fun exitEditMode() {
        editMode = false
        stopShake()
        containers.forEach { c ->
            val close = findClose(c)
            close?.visibility = android.view.View.GONE
            c.rotation = 0f
        }
    }

    private fun startShake(view: android.view.View) {
        // Трясение в режиме редактирования отключается, если анимации выключены системой (reduced motion).
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.rotation = 0f
            return
        }
        val anim = ObjectAnimator.ofFloat(view, "rotation", -2f, 2f)
        anim.duration = 120
        anim.repeatCount = ObjectAnimator.INFINITE
        anim.repeatMode = ObjectAnimator.REVERSE
        anim.start()
        animators.add(anim)
    }

    private fun stopShake() {
        animators.forEach { it.cancel() }
        animators.clear()
        containers.forEach { it.rotation = 0f }
    }

    private fun findClose(container: FrameLayout): ImageButton? {
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v is ImageButton) return v
        }
        return null
    }

    private fun showAddDialog(activity: Activity) {
        val available = MiniAppRegistry.manifests.filter { !visibleIds.contains(it.id) }
        if (available.isEmpty()) {
            Toast.makeText(activity, "Все виджеты уже добавлены", Toast.LENGTH_SHORT).show()
            return
        }
        val names = available.map { it.title }.toTypedArray()
        com.haligali.messenger.ui.modal.AppDialogs.builder(activity)
            .setTitle("Добавить виджет")
            .setItems(names) { _, which ->
                visibleIds.add(available[which].id)
                saveVisible(activity)
                populate(activity, rowRef)
            }
            .show()
    }

    private fun startAutoRefresh() {
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, REFRESH_MS)
    }

    private fun refreshAll() {
        val activity = activityRef ?: return
        visibleIds.forEachIndexed { index, id ->
            val app = MiniAppRegistry.byId(id) ?: return@forEachIndexed
            val container = containers.getOrNull(index) ?: return@forEachIndexed
            val widget = if (container.childCount > 0) container.getChildAt(0) else null
            if (widget != null) app.refreshWidget(activity, widget)
            // Лёгкая пульсация при обновлении.
            container.animate().scaleX(1.06f).scaleY(1.06f).setDuration(140)
                .withEndAction { container.animate().scaleX(1f).scaleY(1f).setDuration(140).start() }.start()
        }
    }

    private fun scheduleWidgetRefresh(activity: Activity) {
        try {
            val constraints = androidx.work.Constraints.Builder()
                .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                .build()
            val req = androidx.work.PeriodicWorkRequestBuilder<WidgetRefreshWorker>(15, java.util.concurrent.TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            androidx.work.WorkManager.getInstance(activity.applicationContext)
                .enqueueUniquePeriodicWork("miniapp_widget_refresh", androidx.work.ExistingPeriodicWorkPolicy.KEEP, req)

            // Одноразовое обновление: чтобы виджет погоды/курса получил данные сразу, а не через 15 мин.
            val once = androidx.work.OneTimeWorkRequestBuilder<WidgetRefreshWorker>()
                .setConstraints(constraints)
                .build()
            androidx.work.WorkManager.getInstance(activity.applicationContext)
                .enqueueUniqueWork("miniapp_widget_refresh_once", androidx.work.ExistingWorkPolicy.KEEP, once)
        } catch (t: Throwable) {}
    }

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()
}
