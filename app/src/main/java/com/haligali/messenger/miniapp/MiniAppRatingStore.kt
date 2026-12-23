package com.haligali.messenger.miniapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Хранилище оценок и отзывов мини-приложений.
 *
 * Два уровня:
 * 1. Локальный кэш (SharedPreferences) — мгновенное чтение getUserRating/getReviews,
 *    работает офлайн. Прежний API сохранён для совместимости.
 * 2. Серверная синхронизация — новые эндпоинты каталога T1:
 *    `GET/POST /api/v1/catalog/{id}/rating` и `GET/POST /api/v1/catalog/{id}/comments`.
 *    Старые `/api/public/miniapps/{id}/rating|review` оставлены для обратной совместимости
 *    (используются мостом WebMiniAppBridge).
 *
 * Все сетевые вызовы асинхронны (фоновый поток + колбэк в главном потоке).
 * При отказе сети используется локальный кэш; повторная синхронизация при соединении.
 */
object MiniAppRatingStore {
    private const val PREFS = "miniapp_ratings"
    private const val KEY_RATING = "rating_"
    private const val KEY_REVIEWS = "reviews_"
    private const val KEY_SRV_REVIEWS = "srv_reviews_"
    private const val KEY_SRV_REVIEWS_TS = "srv_reviews_ts_"

    private const val BASE_URL = "https://hydrachat.online"

    private val handler = Handler(Looper.getMainLooper())

    /** Отзыв с сервера/кеша. */
    data class Review(
        val id: String,
        val userName: String,
        val text: String,
        val rating: Int,
        val createdAt: String
    )

    // ================= синхронно: локальный кэш =================

    @JvmStatic
    fun getUserRating(context: Context, appId: String): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_RATING + appId, 0)
    }

    @JvmStatic
    fun setUserRating(context: Context, appId: String, score: Int) {
        if (score !in 1..5) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_RATING + appId, score).apply()
    }

    @JvmStatic
    fun getReviews(context: Context, appId: String): List<Review> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_REVIEWS + appId, "[]") ?: "[]"
        val out = mutableListOf<Review>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(Review(
                    o.optString("id", ""),
                    o.optString("user_name", ""),
                    o.optString("text", ""),
                    o.optInt("rating", 0),
                    o.optString("created_at", "")
                ))
            }
        } catch (_: Exception) {}
        return out
    }

    /** Обратная совместимость: тексты отзывов. */
    @JvmStatic
    fun getReviewTexts(context: Context, appId: String): List<String> =
        getReviews(context, appId).map { it.text }

    @JvmStatic
    fun addReview(context: Context, appId: String, text: String) {
        addReview(context, appId, text, 0)
    }

    @JvmStatic
    fun addReview(context: Context, appId: String, text: String, score: Int) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val reviews = getReviews(context, appId).toMutableList()
        reviews.add(0, Review(
            UUID.randomUUID().toString(),
            "",
            clean,
            score.coerceIn(0, 5),
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).format(Date())
        ))
        val arr = JSONArray()
        reviews.take(20).forEach {
            val o = JSONObject()
            o.put("id", it.id)
            o.put("user_name", it.userName)
            o.put("text", it.text)
            o.put("rating", it.rating)
            o.put("created_at", it.createdAt)
            arr.put(o)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_REVIEWS + appId, arr.toString()).apply()
    }

    @JvmStatic
    fun reviewCount(context: Context, appId: String): Int = getReviews(context, appId).size

    // ================= асинхронно: сервер =================

    private fun ownUserId(context: Context): String {
        return try {
            val jid = com.haligali.messenger.XmppManager.get(context.applicationContext).ownBareJid()
            if (jid.isNullOrBlank() || jid.startsWith("null@") || jid.startsWith("@")) "" else jid
        } catch (_: Exception) {
            ""
        }
    }

    private fun initData(context: Context): String {
        // Legacy helper kept for callers that still expect a query string; catalog
        // endpoints authenticate the native client with HTTP Basic instead.
        val userId = ownUserId(context)
        val authDate = (System.currentTimeMillis() / 1000).toString()
        val queryId = UUID.randomUUID().toString()
        val params = linkedMapOf(
            "auth_date" to authDate,
            "chat" to "",
            "query_id" to queryId,
            "user" to userId
        )
        return params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
    }

    /** HTTP Basic (XMPP-логин/пароль) для серверных каталоговых эндпоинтов. */
    private fun authHeader(context: Context): String? {
        return try {
            val xm = com.haligali.messenger.XmppManager.get(context.applicationContext)
            val user = xm.ownLocalpart()?.trim()?.lowercase() ?: ""
            val pw = xm.savedPassword() ?: ""
            if (user.isEmpty() || pw.isEmpty()) null
            else "Basic " + android.util.Base64.encodeToString(
                "$user:$pw".toByteArray(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun open(url: String, context: Context): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 12000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "Hydra-Catalog/1.0")
        authHeader(context)?.let { conn.setRequestProperty("Authorization", it) }
        return conn
    }

    /** Оценка текущего пользователя по элементу: сервер, при отказе — локальный кэш. */
    @JvmStatic
    fun fetchUserRating(context: Context, appId: String, callback: (Int) -> Unit) {
        Thread {
            var score = 0
            try {
                val uid = ownUserId(context)
                val q = if (uid.isNotEmpty()) "?user_id=${URLEncoder.encode(uid, "UTF-8")}" else ""
                val conn = open("$BASE_URL/api/v1/catalog/$appId$q", context)
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = JSONObject(text)
                    val viewer = o.optJSONObject("viewer")
                    score = when {
                        viewer != null && viewer.has("my_rating") -> viewer.optInt("my_rating", 0)
                        o.has("score") -> o.optInt("score", 0)
                        o.has("my_rating") -> o.optInt("my_rating", 0)
                        o.has("rating") -> o.optInt("rating", 0)
                        else -> 0
                    }.coerceIn(0, 5)
                    if (score in 1..5) setUserRating(context, appId, score)
                }
            } catch (_: Exception) {}
            if (score == 0) score = getUserRating(context, appId)
            handler.post { callback(score) }
        }.start()
    }

    /** Установить оценку: локально сразу (оптимистично) + POST на сервер. */
    @JvmStatic
    fun setUserRating(context: Context, appId: String, score: Int, callback: (Boolean) -> Unit) {
        if (score !in 1..5) { handler.post { callback(false) }; return }
        setUserRating(context, appId, score)
        Thread {
            var ok = false
            try {
                val conn = open("$BASE_URL/api/v1/catalog/$appId/rating", context)
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val body = JSONObject().put("score", score)
                val uid = ownUserId(context)
                if (uid.isNotEmpty()) body.put("user_id", uid)
                conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                ok = conn.responseCode in 200..299
            } catch (_: Exception) {}
            handler.post { callback(ok) }
        }.start()
    }

    /** Отзывы элемента с сервера (первая страница); при отказе — локальный кэш. */
    @JvmStatic
    fun fetchReviews(context: Context, appId: String, callback: (List<Review>) -> Unit) {
        Thread {
            var reviews = getReviews(context, appId)
            try {
                val conn = open("$BASE_URL/api/v1/catalog/$appId/comments?limit=50", context)
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val o = JSONObject(text)
                    val arr = o.optJSONArray("comments") ?: o.optJSONArray("items") ?: JSONArray()
                    val out = mutableListOf<Review>()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        out.add(Review(
                            item.optString("id", ""),
                            item.optString("user_name", ""),
                            item.optString("text", ""),
                            item.optInt("rating", 0),
                            item.optString("created_at", "")
                        ))
                    }
                    if (out.isNotEmpty()) {
                        reviews = out
                        saveServerReviews(context, appId, out)
                    }
                }
            } catch (_: Exception) {}
            handler.post { callback(reviews) }
        }.start()
    }

    /** Добавить отзыв: локально сразу (оптимистично) + POST на сервер. */
    @JvmStatic
    fun addReview(context: Context, appId: String, text: String, score: Int, callback: (Boolean) -> Unit) {
        if (text.trim().isEmpty()) { handler.post { callback(false) }; return }
        addReview(context, appId, text, score) // локально (оптимистично)
        Thread {
            var ok = false
            try {
                val conn = open("$BASE_URL/api/v1/catalog/$appId/comments", context)
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val body = JSONObject().put("text", text)
                if (score in 1..5) body.put("rating", score)
                val uid = ownUserId(context)
                if (uid.isNotEmpty()) body.put("user_id", uid)
                conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                ok = conn.responseCode in 200..299
            } catch (_: Exception) {}
            handler.post { callback(ok) }
        }.start()
    }


    /** Java-friendly: POST отзыва на сервер без callback (fire-and-forget, локальный кэш обновлён). */
    @JvmStatic
    fun postReviewAsync(context: Context, appId: String, text: String, score: Int) {
        addReview(context, appId, text, score) { _ -> }
    }

    /** Java-friendly: подтянуть отзывы и вызвать callback на главном потоке. */
    @JvmStatic
    fun fetchReviewsAsync(context: Context, appId: String, callback: ReviewsCallback) {
        fetchReviews(context, appId) { list -> callback.onResult(list) }
    }

    /** Java-friendly: установить оценку и вызвать callback на главном потоке. */
    @JvmStatic
    fun setUserRatingAsync(context: Context, appId: String, score: Int, callback: BoolCallback) {
        setUserRating(context, appId, score) { ok -> callback.onResult(ok) }
    }

    /** Java-friendly: добавить отзыв и вызвать callback на главном потоке. */
    @JvmStatic
    fun addReviewAsync(context: Context, appId: String, text: String, score: Int, callback: BoolCallback) {
        addReview(context, appId, text, score) { ok -> callback.onResult(ok) }
    }

    fun interface ReviewsCallback { fun onResult(reviews: List<Review>) }
    fun interface BoolCallback { fun onResult(ok: Boolean) }
    fun interface IntCallback { fun onResult(value: Int) }
    private fun saveServerReviews(context: Context, appId: String, reviews: List<Review>) {
        try {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = JSONArray()
            reviews.forEach {
                val o = JSONObject()
                o.put("id", it.id)
                o.put("user_name", it.userName)
                o.put("text", it.text)
                o.put("rating", it.rating)
                o.put("created_at", it.createdAt)
                arr.put(o)
            }
            sp.edit().putString(KEY_SRV_REVIEWS + appId, arr.toString())
                .putLong(KEY_SRV_REVIEWS_TS + appId, System.currentTimeMillis()).apply()
        } catch (_: Exception) {}
    }
}
