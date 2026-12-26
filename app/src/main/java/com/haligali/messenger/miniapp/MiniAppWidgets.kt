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
    // Один раз добавляем VPN-индикатор существующим пользователям;
    // после ручного удаления флаг не даёт вернуть его снова.
    private const val KEY_VPN_SEEDED = "vpn_indicator_seeded"

    private val defaultVisible = listOf("weather_app", "currency_app", "vpn_indicator")

    private var editMode = false
    // Защита от повторного входа в commitDrag: removeView() рассылает
    // синтетический ACTION_CANCEL, который снова попадает в обработчик жеста.
    private var committing = false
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
            container.tag = id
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
                // Удерживаем жест за собой: после long-press сразу можно тянуть виджет,
                // не давая HorizontalScrollView перехватить движение как скролл.
                it.parent?.requestDisallowInterceptTouchEvent(true)
                enterEditMode()
                true
            }
            // Зажатие+перетаскивание в режиме правки меняет порядок виджетов.
            attachDragHandler(activity, row, container, touch)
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
        val sp = activity.getSharedPreferences(prefsName(activity), android.content.Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_VISIBLE, defaultVisible.joinToString(","))
        raw?.split(",")?.forEach { id ->
            var v = id.trim()
            // Миграция старого id "weather" -> "weather_app".
            if (v == "weather") v = "weather_app"
            if (v.isNotEmpty()) visibleIds.add(v)
        }
        if (visibleIds.isEmpty()) visibleIds.addAll(defaultVisible)
        if (!sp.getBoolean(KEY_VPN_SEEDED, false)) {
            if (!visibleIds.contains("vpn_indicator")) {
                visibleIds.add("vpn_indicator")
                saveVisible(activity)
            }
            sp.edit().putBoolean(KEY_VPN_SEEDED, true).apply()
        }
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
        if (editMode) return // уже в режиме правки: не плодим повторные аниматоры тряски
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

    /**
     * Перетаскивание виджета в режиме правки (влево/вправо) с перестановкой.
     *
     * Модель — индексно-слотовая: решение о перестановке считается из смещения пальца
     * и ширины ячейки, а не из View.left (который между кадрами устаревает).
     * Пока палец ведёт виджет, соседи плавно сдвигаются, освобождая целевую ячейку.
     * В обычном режиме обработчик не перехватывает жесты — работают click/longClick.
     */
    private fun attachDragHandler(
        activity: Activity,
        row: LinearLayout,
        container: FrameLayout,
        touch: android.view.View
    ) {
        val touchSlop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
        var downRawX = 0f
        var dragging = false
        var startIndex = 0
        var targetIndex = 0

        touch.setOnTouchListener { v, ev ->
            if (!editMode) return@setOnTouchListener false
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    dragging = false
                    startIndex = row.indexOfChild(container).coerceAtLeast(0)
                    targetIndex = startIndex
                    // В режиме правки тянем виджет, а не скроллим ряд.
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    false // короткий тап без движения должен дойти до click
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    if (!dragging && kotlin.math.abs(dx) > touchSlop) {
                        dragging = true
                        // Начали перетаскивание: поднимаем виджет и гасим его тряску.
                        stopShakeFor(container)
                        container.animate().cancel()
                        container.scaleX = 1.06f
                        container.scaleY = 1.06f
                        container.alpha = 0.94f
                        container.elevation = dp(activity, 10).toFloat()
                        container.translationZ = dp(activity, 10).toFloat()
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        container.translationX = dx
                        val slot = slotWidthPx(activity, container)
                        val count = widgetChildren(row).size
                        val target = (startIndex + Math.round(dx / slot))
                            .coerceIn(0, (count - 1).coerceAtLeast(0))
                        if (target != targetIndex) {
                            targetIndex = target
                            // Лёгкий тактильный отклик на смену позиции.
                            container.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            reflowNeighbours(row, container, startIndex, targetIndex, slot)
                        }
                        true
                    } else {
                        false
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        // Сбрасываем флаг ДО фиксации: removeView внутри commitDrag
                        // рассылает синтетический ACTION_CANCEL, и без сброса мы бы
                        // вошли в commitDrag рекурсивно (StackOverflowError).
                        dragging = false
                        v.isPressed = false // не даём click сработать после перетаскивания
                        commitDrag(activity, row, startIndex, targetIndex)
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    /** Шаг между ячейками виджета (ширина карточки + правый отступ), в пикселях. */
    private fun slotWidthPx(activity: Activity, container: FrameLayout): Float {
        val lp = container.layoutParams as? LinearLayout.LayoutParams
        val w = if (container.width > 0) container.width else dp(activity, WIDGET_WIDTH_DP)
        val m = lp?.rightMargin ?: dp(activity, WIDGET_MARGIN_DP)
        return (w + m).toFloat().coerceAtLeast(1f)
    }

    /** Виджеты в ряду: у контейнеров виджетов tag = String id, служебные кнопки — без tag. */
    private fun widgetChildren(row: LinearLayout): List<FrameLayout> {
        val out = ArrayList<FrameLayout>()
        for (i in 0 until row.childCount) {
            val c = row.getChildAt(i)
            if (c is FrameLayout && c.tag is String) out.add(c)
        }
        return out
    }

    /**
     * Сдвигает соседей между текущей и целевой ячейкой, освобождая место под
     * перетаскиваемый виджет: ровно на одну ячейку с короткой плавной анимацией.
     */
    private fun reflowNeighbours(row: LinearLayout, dragged: FrameLayout, from: Int, to: Int, slot: Float) {
        widgetChildren(row).forEachIndexed { k, w ->
            if (w === dragged) return@forEachIndexed
            val tx = when {
                to > from && k in (from + 1)..to -> -slot
                to < from && k in to until from -> slot
                else -> 0f
            }
            w.animate().cancel()
            w.animate().translationX(tx)
                .setDuration(150)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    /** Фиксирует виджет на новой позиции, сохраняет порядок и возвращает тряску. */
    private fun commitDrag(activity: Activity, row: LinearLayout, from: Int, to: Int) {
        if (committing) return // защита от повторного входа (см. ACTION_CANCEL от removeView)
        committing = true
        try {
            doCommitDrag(activity, row, from, to)
        } finally {
            committing = false
        }
    }

    private fun doCommitDrag(activity: Activity, row: LinearLayout, from: Int, to: Int) {
        val widgets = widgetChildren(row)
        val present = widgets.mapNotNull { it.tag as? String }
        // Обычный случай: у всех виджетов есть стабильный id — переставляем и сохраняем.
        if (present.size == widgets.size && present.size > 1) {
            val byId = HashMap<String, FrameLayout>()
            widgets.forEach { w -> (w.tag as? String)?.let { byId[it] = w } }
            // Виджеты идут первыми; служебные кнопки («скрыть»/«+») остаются в конце.
            widgets.forEach { row.removeView(it) }
            WidgetLayoutLogic.move(present, from, to).forEachIndexed { i, id ->
                byId[id]?.let { row.addView(it, i) }
            }
            val order = widgetChildren(row).mapNotNull { it.tag as? String }
            // Порядок храним по стабильным id; неизвестные (нет в каталоге) — в конце.
            val missing = visibleIds.filter { it !in order }
            visibleIds.clear()
            visibleIds.addAll(order)
            visibleIds.addAll(missing)
            saveVisible(activity)
            containers.clear()
            containers.addAll(widgetChildren(row))
        }
        // Возврат к «покойному» виду: без подъёма и смещения.
        widgetChildren(row).forEach { w ->
            w.animate().cancel()
            w.translationX = 0f
            w.scaleX = 1f
            w.scaleY = 1f
            w.alpha = 1f
            w.elevation = 0f
            w.translationZ = 0f
        }
        // В режиме правки заново включаем тряску, без дублей аниматоров.
        if (editMode) {
            stopShake()
            containers.forEach { startShake(it) }
        }
    }

    private fun stopShakeFor(view: android.view.View) {
        val toRemove = animators.filter { it.target === view }
        toRemove.forEach { it.cancel(); view.rotation = 0f; animators.remove(it) }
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
            Toast.makeText(activity, activity.getString(R.string.miniapp_widgets_all_added), Toast.LENGTH_SHORT).show()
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

    /**
     * Вызывается из ChatsActivity.onResume: виджет VPN должен обновиться
     * сразу после возврата в приложение (пользователь мог включить/выключить VPN).
     */
    fun onResume(activity: Activity) {
        if (activityRef !== activity || rowRef == null) return
        if (editMode || isHidden(activity)) return
        refreshAll()
        startAutoRefresh()
    }

    private fun startAutoRefresh() {
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, REFRESH_MS)
    }

    /** Немедленно перечитывает сохранённые данные виджетов (например, после возврата из мини-приложения). */
    fun refreshNow(activity: Activity) {
        activityRef = activity
        refreshAll()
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
