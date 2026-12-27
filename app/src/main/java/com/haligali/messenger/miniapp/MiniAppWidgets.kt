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
    // Одноразовая инициализация списка виджетов значениями default_visible
    // из API. В APK нет захардкоженных id виджетов.
    private const val KEY_SEEDED = "widgets_seeded"
    private const val KEY_SEEDED_V2 = "widgets_seeded_v2"
    // Старые id виджетов (до выделения виджетов в отдельные сущности API).
    private val LEGACY_WIDGET_IDS = mapOf(
        "weather_app" to "weather_widget",
        "weather" to "weather_widget",
        "weather_web" to "weather_widget",
        "currency_app" to "currency_widget",
        "currency" to "currency_widget",
        "vpn_indicator" to "vpn_widget",
        "vpn" to "vpn_widget",
        "bridge" to "bridge_widget"
    )

    private var editMode = false
    // Защита от повторного входа в commitDrag: removeView() рассылает
    // синтетический ACTION_CANCEL, который снова попадает в обработчик жеста.
    private var committing = false
    private val visibleIds = mutableListOf<String>()
    private val containers = mutableListOf<FrameLayout>()
    private val animators = mutableListOf<ObjectAnimator>()

    private var activityRef: Activity? = null
    private var rowRef: LinearLayout? = null
    // Изменения (добавить/убрать виджет) могли прийти с другого экрана,
    // пока главная на паузе: пересоберём ленту при возврате в onResume.
    private var needsRepopulate = false
    // Что реально отрисовано в строке: фоновое обновление каталога не должно
    // пересобирать view без изменений, иначе пропадает долгий тап.
    private var rendered = false
    private var renderedHidden = false
    private var renderedManifests: List<WidgetManifest> = emptyList()
    // Палец сейчас на карточке (от ACTION_DOWN до ACTION_UP/CANCEL).
    private var touchActive = false

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshAll()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    fun populate(activity: Activity, row: LinearLayout?) {
        // Виджеты отключены в базовой версии: без строки на главной ничего не рисуем.
        if (row == null) return
        // Сетевой каталог виджетов — только при первом bind, иначе клик по
        // "скрыть/добавить" может блокировать UI.
        val firstBind = rowRef == null
        activityRef = activity
        rowRef = row
        if (firstBind) {
            try { MiniAppRegistry.refreshCatalog(activity) } catch (t: Throwable) {}
            try { WidgetRegistry.loadCached(activity) } catch (t: Throwable) {}
            // Старый кэш каталога (2 виджета) принудительно обновляем, чтобы
            // вернуть пропавшие «Валюту» и «Мосты» без ожидания TTL.
            val staleCatalog = WidgetRegistry.widgets.size < 3
                    || WidgetRegistry.widgets.none { it.id == "bridge_widget" || it.miniappId == "bridge" }
            try {
                WidgetRegistry.refresh(activity, force = staleCatalog) {
                    activity.runOnUiThread { repopulateFromCatalog(activity) }
                }
            } catch (t: Throwable) {}
        }
        val hidden = isHidden(activity)
        bindToggle(activity, hidden)
        if (row == null) {
            rendered = false
            renderedHidden = false
            renderedManifests = emptyList()
            touchActive = false
            return
        }
        needsRepopulate = false
        touchActive = false
        // Пересборка ленты всегда сбрасывает режим правки, чтобы он не залипал
        // после возврата на экран или обновления каталога.
        if (editMode) exitEditMode()

        // Скрытые виджеты убираем полностью (GONE), чтобы список чатов занимал место.
        val hsv = row.parent as? android.widget.HorizontalScrollView
        if (hidden) {
            hsv?.visibility = android.view.View.GONE
            stopShake()
            row.removeAllViews()
            containers.clear()
            rendered = true
            renderedHidden = true
            renderedManifests = emptyList()
            return
        }
        hsv?.visibility = android.view.View.VISIBLE

        stopShake()
        row.removeAllViews()
        containers.clear()

        loadVisible(activity)

        for (id in visibleIds) {
            val manifest = WidgetRegistry.byId(id) ?: continue
            val widget = WebWidgetView(activity, manifest)

            val container = FrameLayout(activity)
            container.tag = id
            val widthPx = dp(activity, WIDGET_WIDTH_DP)
            val heightPx = dp(activity, WIDGET_HEIGHT_DP)
            val marginPx = dp(activity, WIDGET_MARGIN_DP)
            val params = LinearLayout.LayoutParams(widthPx, heightPx)
            params.setMargins(0, 0, marginPx, 0)
            container.layoutParams = params

            // Контент виджета (WebView) не должен перехватывать тапы.
            widget.isClickable = false
            widget.isLongClickable = false
            container.addView(widget)

            // Прозрачный overlay поверх WebView для надёжного клика/долгого тапа.
            // WebWidgetView имеет elevation 4dp, поэтому overlay поднимаем выше (6dp),
            // иначе WebView получает касание первым и «съедает» жест.
            val touch = android.view.View(activity)
            touch.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            touch.isClickable = true
            touch.isLongClickable = true
            touch.elevation = dp(activity, 6).toFloat()
            val longPressed = BooleanArray(1)
            touch.setOnClickListener {
                // Тап всегда открывает приложение/виджет. Если были в режиме правки —
                // заодно выходим из него, не заставляя тапать второй раз.
                if (editMode) exitEditMode()
                com.haligali.messenger.util.UiHaptics.tap(it)
                WidgetRegistry.open(activity, manifest)
            }
            touch.setOnLongClickListener {
                // Удерживаем жест за собой: после long-press сразу можно тянуть виджет,
                // не давая HorizontalScrollView перехватить движение как скролл.
                longPressed[0] = true
                it.parent?.requestDisallowInterceptTouchEvent(true)
                com.haligali.messenger.util.UiHaptics.longPress(it)
                enterEditMode()
                true
            }
            // Зажатие+перетаскивание в режиме правки меняет порядок виджетов.
            attachDragHandler(activity, row, container, touch, longPressed)
            container.addView(touch)

            // Красный крестик удаления: в правом верхнем углу, удобная тап-зона 30dp.
            val close = ImageButton(activity)
            close.setImageResource(R.drawable.ic_close)
            close.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            close.setPadding(dp(activity, 7), dp(activity, 7), dp(activity, 7), dp(activity, 7))
            close.setColorFilter(android.graphics.Color.WHITE)
            val closeBg = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.parseColor("#E53935"))
            }
            close.background = closeBg
            close.contentDescription = activity.getString(R.string.miniapp_widgets_remove)
            close.visibility = if (editMode) android.view.View.VISIBLE else android.view.View.GONE
            val closeSize = dp(activity, 30)
            val closeParams = FrameLayout.LayoutParams(closeSize, closeSize)
            closeParams.gravity = android.view.Gravity.TOP or android.view.Gravity.END
            closeParams.setMargins(0, dp(activity, 1), dp(activity, 1), 0)
            close.layoutParams = closeParams
            close.elevation = dp(activity, 8).toFloat()
            close.setOnClickListener { confirmRemove(activity, id, manifest.title) }
            container.addView(close)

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

        rendered = true
        renderedHidden = false
        renderedManifests = currentManifests()

        if (!editMode) startAutoRefresh()
    }

    private fun currentManifests(): List<WidgetManifest> =
        visibleIds.mapNotNull { WidgetRegistry.byId(it) }

    /**
     * Пересобирает ленту после фонового обновления каталога только при реальных
     * изменениях (набор, порядок, содержимое виджетов или видимость строки).
     * Во время касания/режима правки view не трогаем: их удаление отменяет
     * системный long-press, и пользователь видит, что «зажатие не работает».
     */
    private fun repopulateFromCatalog(activity: Activity) {
        if (activityRef !== activity || rowRef == null) return
        if (editMode || touchActive) return
        val hidden = isHidden(activity)
        if (hidden) {
            if (rendered && renderedHidden) return
        } else {
            loadVisible(activity)
            if (rendered && !renderedHidden && currentManifests() == renderedManifests) return
        }
        populate(activity, rowRef)
    }

    private fun bindToggle(activity: Activity, hidden: Boolean) {
        val toggle = activity.findViewById<ImageButton>(R.id.widgetsToggle) ?: return
        toggle.setImageResource(if (hidden) R.drawable.ic_eye_off else R.drawable.ic_eye)
        toggle.setColorFilter(activity.getColor(R.color.chats_text_primary))
        toggle.contentDescription = activity.getString(
            if (hidden) R.string.miniapp_widgets_show else R.string.miniapp_widgets_hide
        )
        toggle.setOnClickListener { setHidden(activity, !isHidden(activity)) }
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
        val raw = sp.getString(KEY_VISIBLE, "") ?: ""
        val rawIds = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val saved = rawIds.map { LEGACY_WIDGET_IDS[it] ?: it }.distinct()
        val known = WidgetRegistry.widgets.map { it.id }.toSet()
        if (known.isEmpty()) {
            visibleIds.addAll(saved)
            return
        }
        // Оставляем только реально существующие виджеты из API.
        visibleIds.addAll(saved.filter { it in known })
        val migratedV2 = sp.getBoolean(KEY_SEEDED_V2, false)
        if (!migratedV2) {
            // Одноразовое восстановление дефолтных виджетов после миграции id
            // (у пользователей, у которых они пропали из-за смены каталога).
            for (id in WidgetRegistry.defaultIds()) {
                if (id !in visibleIds) visibleIds.add(id)
            }
            val catalogReady = WidgetRegistry.widgets.size >= 3
                    || WidgetRegistry.widgets.any { it.id == "currency_widget" || it.id == "bridge_widget" }
            val editor = sp.edit()
            if (!sp.getBoolean(KEY_SEEDED, false)) editor.putBoolean(KEY_SEEDED, true)
            if (catalogReady) editor.putBoolean(KEY_SEEDED_V2, true)
            editor.apply()
            saveVisible(activity)
        } else if (visibleIds.toSet() != rawIds.toSet()) {
            saveVisible(activity)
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
        refreshHomeIfCurrent(activity)
    }

    /**
     * Убирает виджет с главного экрана без тоста. Нужен там, где своё сообщение
     * уже показано (например, при удалении приложения: «Приложение удалено»),
     * чтобы не было двух всплывающих подсказок подряд.
     */
    fun removeWidgetQuietly(activity: Activity, id: String) {
        loadVisible(activity)
        if (visibleIds.remove(id)) {
            saveVisible(activity)
            // Пересоберём главную при следующем возврате на неё.
            needsRepopulate = true
            if (activityRef === activity && rowRef != null) {
                refreshHomeIfCurrent(activity)
            }
        }
    }

    /** Добавляет привязанный к мини-приложению виджет, если он опубликован в API. */
    fun addWidgetForMiniApp(activity: Activity, appId: String) {
        WidgetRegistry.loadCached(activity)
        val w = WidgetRegistry.widgetForMiniapp(appId)
        if (w == null) {
            Toast.makeText(activity, activity.getString(R.string.miniapp_widgets_all_added), Toast.LENGTH_SHORT).show()
            return
        }
        addWidget(activity, w.id)
    }

    fun attachedWidgetId(appId: String): String? = WidgetRegistry.widgetForMiniapp(appId)?.id

    /** Добавляет виджет на главный экран («добавить к себе»). */
    fun addWidget(activity: Activity, id: String) {
        loadVisible(activity)
        if (!visibleIds.contains(id)) {
            visibleIds.add(id)
            saveVisible(activity)
        }
        Toast.makeText(activity, activity.getString(R.string.miniapp_widget_added), Toast.LENGTH_SHORT).show()
        refreshHomeIfCurrent(activity)
    }

    /**
     * Обновляет ленту виджетов на главной. Если вызов пришёл с другого экрана
     * (каталог/детальная карточка), просто помечаем главную к пересборке в onResume,
     * чтобы не трогать view чужой activity.
     */
    private fun refreshHomeIfCurrent(activity: Activity) {
        needsRepopulate = true
        val targetRow = activity.findViewById<LinearLayout>(R.id.miniAppWidgetsRow)
        if (targetRow != null) {
            rowRef = targetRow
            activityRef = activity
            populate(activity, targetRow)
        } else if (activityRef === activity && rowRef != null) {
            populate(activity, rowRef)
        }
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
        touch: android.view.View,
        longPressed: BooleanArray
    ) {
        val touchSlop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
        var downRawX = 0f
        var dragging = false
        var startIndex = 0
        var targetIndex = 0

        touch.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    dragging = false
                    longPressed[0] = false
                    startIndex = row.indexOfChild(container).coerceAtLeast(0)
                    targetIndex = startIndex
                    if (editMode) {
                        // В режиме правки тянем виджет, а не скроллим ряд.
                        touchActive = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    } else {
                        // В обычном режиме не вмешиваемся: пусть работают
                        // click, longClick и горизонтальный скролл ряда.
                        // touchActive не ставим: при return false мы не получим UP/CANCEL.
                        false
                    }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!editMode) return@setOnTouchListener false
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
                        // В режиме правки удерживаем жест, чтобы скролл ряда не перехватил тап.
                        true
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    touchActive = false
                    if (!editMode) return@setOnTouchListener false
                    if (dragging) {
                        // Сбрасываем флаг ДО фиксации: removeView внутри commitDrag
                        // рассылает синтетический ACTION_CANCEL, и без сброса мы бы
                        // вошли в commitDrag рекурсивно (StackOverflowError).
                        dragging = false
                        v.isPressed = false // не даём click сработать после перетаскивания
                        commitDrag(activity, row, startIndex, targetIndex)
                        true
                    } else if (longPressed[0]) {
                        // Это отпускание после долгого тапа: не открываем приложение.
                        longPressed[0] = false
                        v.isPressed = false
                        true
                    } else {
                        // Короткий тап в режиме правки — открываем приложение/виджет.
                        v.isPressed = false
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) v.performClick()
                        true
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
        WidgetRegistry.loadCached(activity)
        val available = WidgetRegistry.widgets.filter { !visibleIds.contains(it.id) }
        if (available.isEmpty()) {
            Toast.makeText(activity, activity.getString(R.string.miniapp_widgets_all_added), Toast.LENGTH_SHORT).show()
            return
        }
        val names = available.map { it.title }.toTypedArray()
        com.haligali.messenger.ui.modal.AppDialogs.builder(activity)
            .setTitle(activity.getString(R.string.miniapp_widgets_add_title))
            .setItems(names) { _, which ->
                visibleIds.add(available[which].id)
                saveVisible(activity)
                populate(activity, rowRef)
            }
            .show()
    }

    /**
     * Вызывается из ChatsActivity.onResume: виджет VPN должен обновиться
     * сразу после возврата в приложение (пользователь мог включить/выключить VPN),
     * а изменения из каталога (добавили/убрали виджет) — сразу появиться на главной.
     */
    fun onResume(activity: Activity) {
        if (activityRef !== activity || rowRef == null) return
        if (needsRepopulate) {
            needsRepopulate = false
            exitEditMode()
            populate(activity, rowRef)
        } else if (editMode) {
            // Не оставляем «трясущийся» режим правки после ухода с экрана.
            exitEditMode()
        }
        if (isHidden(activity)) return
        try {
            WidgetRegistry.refresh(activity, force = false) {
                activity.runOnUiThread { repopulateFromCatalog(activity) }
            }
        } catch (_: Throwable) {}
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
        containers.forEachIndexed { index, container ->
            val web = container.getChildAt(0) as? WebWidgetView
            if (web != null) web.refresh()
            // Лёгкая пульсация при обновлении.
            container.animate().scaleX(1.06f).scaleY(1.06f).setDuration(140)
                .withEndAction { container.animate().scaleX(1f).scaleY(1f).setDuration(140).start() }.start()
        }
    }

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()
}
