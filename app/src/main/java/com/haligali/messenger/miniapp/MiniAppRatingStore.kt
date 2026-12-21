package com.haligali.messenger.miniapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Локальное хранилище оценок и отзывов мини-приложений.
 * По аналогии с рейтингом ботов: одна оценка 1..5 на устройство.
 */
object MiniAppRatingStore {
    private const val PREFS = "miniapp_ratings"
    private const val KEY_RATING = "rating_"
    private const val KEY_REVIEWS = "reviews_"

    fun getUserRating(context: Context, appId: String): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_RATING + appId, 0)
    }

    fun setUserRating(context: Context, appId: String, score: Int) {
        if (score !in 1..5) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_RATING + appId, score).apply()
    }

    fun getReviews(context: Context, appId: String): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_REVIEWS + appId, "[]") ?: "[]"
        val out = mutableListOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) out.add(arr.optString(i))
        } catch (_: Throwable) {}
        return out
    }

    fun addReview(context: Context, appId: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val reviews = getReviews(context, appId).toMutableList()
        reviews.add(0, clean)
        val arr = JSONArray()
        reviews.take(20).forEach { arr.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_REVIEWS + appId, arr.toString()).apply()
    }

    fun reviewCount(context: Context, appId: String): Int = getReviews(context, appId).size
}