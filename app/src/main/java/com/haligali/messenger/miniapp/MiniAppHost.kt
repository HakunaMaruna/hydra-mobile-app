package com.haligali.messenger.miniapp

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout

object MiniAppHost {
    private const val TAG = "miniapp_host"

    fun show(activity: Activity, app: MiniApp) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        close(activity)
        val container = FrameLayout(activity)
        container.tag = TAG
        container.setBackgroundColor(0xCC000000.toInt())

        val column = LinearLayout(activity)
        column.orientation = LinearLayout.VERTICAL
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        column.layoutParams = lp

        val header = LinearLayout(activity)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))

        val title = android.widget.TextView(activity)
        title.text = app.title
        title.setTextColor(0xFFFFFFFF.toInt())
        title.textSize = 18f
        title.setTypeface(null, android.graphics.Typeface.BOLD)
        val titleLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        title.layoutParams = titleLp
        header.addView(title)

        val close = ImageButton(activity)
        close.setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
        close.background = null
        close.setOnClickListener { close(activity) }
        header.addView(close)

        column.addView(header)
        column.addView(app.createView(activity))

        container.addView(column)
        content.addView(container)
    }

    fun close(activity: Activity) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        for (i in content.childCount - 1 downTo 0) {
            val v = content.getChildAt(i)
            if (v.tag == TAG) content.removeView(v)
        }
    }

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()
}
