package com.haligali.messenger.miniapp

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback

object MiniAppHost {
    private const val TAG = "miniapp_host"

    fun show(activity: Activity, app: MiniApp) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        close(activity)

        val container = FrameLayout(activity)
        container.tag = TAG
        container.setBackgroundColor(0xFF111318.toInt())

        val column = LinearLayout(activity)
        column.orientation = LinearLayout.VERTICAL
        column.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )

        val header = LinearLayout(activity)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = android.view.Gravity.CENTER_VERTICAL
        header.setPadding(dp(activity, 4), dp(activity, 8), dp(activity, 8), dp(activity, 8))
        header.setBackgroundColor(0xFF1A1D24.toInt())

        val back = ImageButton(activity)
        back.setImageResource(com.haligali.messenger.R.drawable.ic_back)
        back.background = null
        back.setColorFilter(0xFFFFFFFF.toInt())
        back.contentDescription = activity.getString(com.haligali.messenger.R.string.back)
        back.setOnClickListener { close(activity) }
        header.addView(back)

        val avatar = TextView(activity)
        avatar.text = app.title.take(1).uppercase()
        avatar.setTextColor(0xFFFFFFFF.toInt())
        avatar.gravity = android.view.Gravity.CENTER
        avatar.textSize = 14f
        avatar.setTypeface(null, android.graphics.Typeface.BOLD)
        val avatarLp = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
        avatarLp.setMargins(dp(activity, 6), 0, dp(activity, 10), 0)
        avatar.layoutParams = avatarLp
        avatar.background = activity.getDrawable(com.haligali.messenger.R.drawable.avatar_bg)
        header.addView(avatar)

        val title = TextView(activity)
        title.text = app.title
        title.setTextColor(0xFFFFFFFF.toInt())
        title.textSize = 16f
        title.setTypeface(null, android.graphics.Typeface.BOLD)
        title.maxLines = 1
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        val titleLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        title.layoutParams = titleLp
        header.addView(title)

        val closeBtn = ImageButton(activity)
        closeBtn.setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
        closeBtn.background = null
        closeBtn.setColorFilter(0xFFA9ABB1.toInt())
        closeBtn.setOnClickListener { close(activity) }
        header.addView(closeBtn)

        val divider = View(activity)
        divider.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 1)
        )
        divider.setBackgroundColor(0x22FFFFFF)

        column.addView(header)
        column.addView(divider)

        val contentFrame = FrameLayout(activity)
        contentFrame.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        )
        contentFrame.addView(app.createView(activity))
        column.addView(contentFrame)

        container.addView(column)
        content.addView(container)

        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { close(activity) }
        }
        (activity as? androidx.activity.ComponentActivity)?.onBackPressedDispatcher?.addCallback(callback)
        container.tag = TAG to callback
    }

    fun close(activity: Activity) {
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
}
