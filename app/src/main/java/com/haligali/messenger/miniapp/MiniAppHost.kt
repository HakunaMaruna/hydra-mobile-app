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

    fun show(activity: Activity, app: MiniApp, bottomSheet: Boolean = false) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        close(activity)

        val container = FrameLayout(activity)
        container.tag = TAG
        container.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.chats_bg))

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

        val header = LinearLayout(activity)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = android.view.Gravity.CENTER_VERTICAL
        header.setPadding(dp(activity, 4), dp(activity, 8), dp(activity, 8), dp(activity, 8))
        header.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.hg_surface_2))

        val back = ImageButton(activity)
        back.setImageResource(com.haligali.messenger.R.drawable.ic_back)
        back.background = null
        back.setColorFilter(activity.getColor(com.haligali.messenger.R.color.text_primary))
        back.contentDescription = activity.getString(com.haligali.messenger.R.string.back)
        back.setOnClickListener { close(activity) }
        header.addView(back)

        val avatar = TextView(activity)
        avatar.text = app.title.take(1).uppercase()
        avatar.setTextColor(activity.getColor(com.haligali.messenger.R.color.text_primary))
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
        title.setTextColor(activity.getColor(com.haligali.messenger.R.color.text_primary))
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
        addBtn.setColorFilter(activity.getColor(com.haligali.messenger.R.color.text_secondary))
        addBtn.contentDescription = "Добавить к себе"
        addBtn.setOnClickListener { MiniAppWidgets.addWidget(activity, app.id) }
        header.addView(addBtn)

        val closeBtn = ImageButton(activity)
        closeBtn.setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
        closeBtn.background = null
        closeBtn.setColorFilter(activity.getColor(com.haligali.messenger.R.color.text_secondary))
        closeBtn.setOnClickListener { close(activity) }
        header.addView(closeBtn)

        val divider = View(activity)
        divider.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 1)
        )
        divider.setBackgroundColor(0x22FFFFFF)

        column.addView(header)
        column.addView(divider)

        // Рейтинг и отзывы мини-приложения (по аналогии с ботами): нативная
        // модалка с оценкой 1..5 и комментарием, в стиле приложения.
        val ratingRow = LinearLayout(activity)
        ratingRow.orientation = LinearLayout.HORIZONTAL
        ratingRow.gravity = android.view.Gravity.CENTER_VERTICAL
        ratingRow.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
        ratingRow.setBackgroundColor(activity.getColor(com.haligali.messenger.R.color.hg_surface_3))

        val ratingText = TextView(activity)
        ratingText.setTextColor(activity.getColor(com.haligali.messenger.R.color.text_secondary))
        ratingText.textSize = 13f
        val ratingLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        ratingText.layoutParams = ratingLp
        ratingRow.addView(ratingText)

        val rateBtn = android.widget.Button(activity)
        rateBtn.text = "Оценить"
        rateBtn.textSize = 12f
        rateBtn.setBackgroundResource(com.haligali.messenger.R.drawable.bg_button)
        rateBtn.setTextColor(activity.getColor(com.haligali.messenger.R.color.text_primary))
        rateBtn.setOnClickListener {
            var selected = MiniAppRatingStore.getUserRating(activity, app.id)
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
                star.textSize = 28f
                star.setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
                val value = i + 1
                star.setOnClickListener { selected = value; refreshStars() }
                starViews[i] = star
                starsRow.addView(star)
            }
            refreshStars()
            root.addView(starsRow)

            val comment = android.widget.EditText(activity)
            comment.hint = "Комментарий (необязательно)"
            comment.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
            val commentLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            commentLp.setMargins(0, dp(activity, 8), 0, 0)
            comment.layoutParams = commentLp
            root.addView(comment)

            val dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(activity)
                .setTitle("Оценка ${app.title}")
                .setView(root)
                .setPositiveButton("Отправить") { _, _ ->
                    if (selected in 1..5) {
                        MiniAppRatingStore.setUserRating(activity, app.id, selected)
                        submitRating(activity, app, selected)
                    }
                    val text = comment.text.toString().trim()
                    if (text.isNotEmpty()) {
                        MiniAppRatingStore.addReview(activity, app.id, text)
                        submitReview(activity, app, text)
                    }
                    updateRatingUi(activity, app.id, ratingText)
                    android.widget.Toast.makeText(activity, "Спасибо! Оценка отправлена.", android.widget.Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Отмена", null)
                .create()
            com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg)
        }
        ratingRow.addView(rateBtn)

        updateRatingUi(activity, app.id, ratingText)
        // Асинхронно подтягиваем реальные данные с сервера.
        fetchServerRatings(activity, app.id, ratingText)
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
        ratingText: TextView
    ) {
        val userRating = MiniAppRatingStore.getUserRating(activity, appId)
        val reviews = MiniAppRatingStore.reviewCount(activity, appId)
        ratingText.text = "Ваша оценка: ${if (userRating > 0) userRating else "—"} · отзывов: $reviews"
    }

    private fun getInitData(activity: Activity, app: MiniApp): String {
        return if (app is WebMiniApp) {
            try { WebMiniAppBridge(activity, app).initData() } catch (t: Throwable) { "" }
        } else ""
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
                        ratingText.text = "Рейтинг: ${if (avg >= 0) String.format("%.1f", avg) else "—"} · отзывов: $count"
                    }
                }
            } catch (t: Throwable) {}
        }.start()
    }

    private fun submitRating(activity: Activity, app: MiniApp, score: Int) {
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
                conn.responseCode
            } catch (t: Throwable) {}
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
                conn.responseCode
            } catch (t: Throwable) {}
        }.start()
    }
}
