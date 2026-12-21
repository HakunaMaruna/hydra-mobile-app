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

        val addBtn = ImageButton(activity)
        addBtn.setImageResource(android.R.drawable.ic_input_add)
        addBtn.background = null
        addBtn.setColorFilter(0xFFA9ABB1.toInt())
        addBtn.contentDescription = "Добавить к себе"
        addBtn.setOnClickListener { MiniAppWidgets.addWidget(activity, app.id) }
        header.addView(addBtn)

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

        // Рейтинг и отзывы мини-приложения (по аналогии с ботами).
        val ratingRow = LinearLayout(activity)
        ratingRow.orientation = LinearLayout.HORIZONTAL
        ratingRow.gravity = android.view.Gravity.CENTER_VERTICAL
        ratingRow.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
        ratingRow.setBackgroundColor(0x11FFFFFF)

        val ratingText = TextView(activity)
        ratingText.setTextColor(0xFFA9ABB1.toInt())
        ratingText.textSize = 13f
        ratingRow.addView(ratingText)

        val stars = arrayOfNulls<TextView>(5)
        for (i in 0 until 5) {
            val star = TextView(activity)
            star.text = "★"
            star.textSize = 18f
            star.setPadding(dp(activity, 2), 0, dp(activity, 2), 0)
            val value = i + 1
            star.setOnClickListener {
                MiniAppRatingStore.setUserRating(activity, app.id, value)
                updateRatingUi(activity, app.id, ratingText, stars)
                android.widget.Toast.makeText(activity, "Спасибо! Оценка отправлена.", android.widget.Toast.LENGTH_SHORT).show()
            }
            stars[i] = star
            ratingRow.addView(star)
        }

        val reviewBtn = android.widget.Button(activity)
        reviewBtn.text = "Отзыв"
        reviewBtn.textSize = 12f
        reviewBtn.setBackgroundResource(com.haligali.messenger.R.drawable.bg_modal_button)
        reviewBtn.setTextColor(0xFFFFFFFF.toInt())
        reviewBtn.setOnClickListener {
            val input = android.widget.EditText(activity)
            input.hint = "Ваш отзыв"
            input.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
            val dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(activity)
                .setTitle("Отзыв о ${app.title}")
                .setView(input)
                .setPositiveButton("Отправить") { _, _ ->
                    MiniAppRatingStore.addReview(activity, app.id, input.text.toString())
                    updateRatingUi(activity, app.id, ratingText, stars)
                    android.widget.Toast.makeText(activity, "Спасибо за отзыв!", android.widget.Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Отмена", null)
                .create()
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg)
        }
        val reviewLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        reviewLp.setMargins(dp(activity, 8), 0, 0, 0)
        reviewBtn.layoutParams = reviewLp
        ratingRow.addView(reviewBtn)

        updateRatingUi(activity, app.id, ratingText, stars)
        column.addView(ratingRow)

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

    private fun updateRatingUi(
        activity: Activity,
        appId: String,
        ratingText: TextView,
        stars: Array<TextView?>
    ) {
        val userRating = MiniAppRatingStore.getUserRating(activity, appId)
        val reviews = MiniAppRatingStore.reviewCount(activity, appId)
        ratingText.text = "Ваша оценка: ${if (userRating > 0) userRating else "—"} · отзывов: $reviews"
        for (i in 0 until 5) {
            val star = stars[i] ?: continue
            star.setTextColor(if (i + 1 <= userRating) 0xFFFFC107.toInt() else 0xFF555555.toInt())
        }
    }
}
