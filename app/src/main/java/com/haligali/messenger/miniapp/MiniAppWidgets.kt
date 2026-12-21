package com.haligali.messenger.miniapp

import android.app.Activity
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * Заполняет ряд виджетов мини-приложений под поиском.
 *
 * Виджеты делаются узкими, чтобы на экране помещались два штуки,
 * а остальные прокручивались горизонтально.
 */
object MiniAppWidgets {
    // Ширина одного виджета. Два таких виджета + отступ помещаются на экран.
    private const val WIDGET_WIDTH_DP = 140
    private const val WIDGET_MARGIN_DP = 8

    fun populate(activity: Activity, row: LinearLayout?) {
        if (row == null) return
        row.removeAllViews()

        for (app in MiniAppRegistry.apps) {
            val widget = app.createWidget(activity)

            // Размер виджета: 140dp, чтобы на экране помещались два.
            val widthPx = dp(activity, WIDGET_WIDTH_DP)
            val marginPx = dp(activity, WIDGET_MARGIN_DP)
            val params = LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            params.setMargins(0, 0, marginPx, 0)
            widget.layoutParams = params

            row.addView(widget)
        }
    }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
