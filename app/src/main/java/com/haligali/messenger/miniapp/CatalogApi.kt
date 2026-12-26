package com.haligali.messenger.miniapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * HTTP-клиент серверного каталога `/api/v1/catalog` (лента, деталка, установка,
 * оценки, отзывы, жалобы). Авторизация — HTTP Basic с логином/паролем XMPP
 * (тот же аккаунт, что у `/api/me/bots`), поэтому операции привязаны к
 * реальному пользователю без неподделываемого initData.
 *
 * Парсинг вынесен в чистые функции (`parsePage`, `parseDetail`, `parseComments`),
 * чтобы его можно было проверить JVM unit-тестами.
 */
object CatalogApi {
    const val BASE_PRIMARY = "https://hydrachat.online"
    const val BASE_FALLBACK = "https://panel.hydrachat.online"

    data class CatalogItem(
        @JvmField val id: String,
        @JvmField val type: String,
        @JvmField val title: String,
        @JvmField val subtitle: String,
        @JvmField val description: String,
        @JvmField val icon: String,
        @JvmField val photo: String,
        @JvmField val url: String,
        @JvmField val owner: String,
        @JvmField val status: String,
        @JvmField val category: String,
        @JvmField val tags: List<String>,
        @JvmField val screenshots: List<String>,
        @JvmField val badges: List<String>,
        // Разрешения из манифеста (network, storage, chat, vpn_status).
        // Нужны, чтобы запуск из комнаты/каталога не терял права мини-аппа.
        @JvmField val permissions: List<String>,
        @JvmField val isRecommended: Boolean,
        @JvmField val isFeatured: Boolean,
        @JvmField val installsCount: Int,
        @JvmField val usersCount: Int,
        @JvmField val ratingAvg: Double,
        @JvmField val ratingCount: Int,
        @JvmField val commentsCount: Int,
        @JvmField val installed: Boolean,
        @JvmField val myRating: Int,
        @JvmField val canInstall: Boolean,
        @JvmField val createdAt: String = "",
        // Виджет — отдельная сущность каталога (type="widget").
        // miniappId != "" — вариант «виджет у мини-приложения»;
        // пустой — самостоятельный виджет (id заканчивается на _widget).
        @JvmField val miniappId: String = "",
        @JvmField val openUrl: String = "",
        @JvmField val defaultVisible: Boolean = false,
        @JvmField val widgetKind: String = ""
    )

    data class CatalogComment(
        @JvmField val id: String,
        @JvmField val userId: String,
        @JvmField val userName: String,
        @JvmField val text: String,
        @JvmField val rating: Int,
        @JvmField val createdAt: String
    )

    data class CatalogPage(
        @JvmField val items: List<CatalogItem>,
        @JvmField val total: Int,
        @JvmField val limit: Int,
        @JvmField val offset: Int
    )

    data class CatalogDetail(
        @JvmField val item: CatalogItem,
        @JvmField val screenshots: List<String>,
        @JvmField val comments: List<CatalogComment>,
        @JvmField val commentsTotal: Int,
        @JvmField val ratingDistribution: Map<Int, Int>
    )

    data class RoomApps(
        @JvmField val apps: List<CatalogItem>,
        @JvmField val widgets: List<CatalogItem>,
        @JvmField val canManage: Boolean,
        @JvmField val canManageWidgets: Boolean
    )

    data class RequestResult(@JvmField val code: Int, @JvmField val body: String)

    // ---------------- pure parsing (unit-tested) ----------------

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "").trim()
            if (v.isNotEmpty() && !out.contains(v)) out.add(v)
        }
        return out
    }

    @JvmStatic
    fun parseItem(o: JSONObject): CatalogItem? {
        val id = o.optString("id", "").trim().lowercase()
        if (id.isEmpty()) return null
        val stats = o.optJSONObject("stats") ?: JSONObject()
        val viewer = o.optJSONObject("viewer") ?: JSONObject()
        val ratingAvg = if (stats.has("rating_avg") && !stats.isNull("rating_avg"))
            stats.optDouble("rating_avg", -1.0) else -1.0
        val myRating = if (viewer.has("my_rating") && !viewer.isNull("my_rating"))
            viewer.optInt("my_rating", 0) else 0
        val badges = stringList(o.optJSONArray("badges"))
        val recommended = o.optBoolean("is_recommended", false)
        return CatalogItem(
            id = id,
            type = o.optString("type", "miniapp").lowercase(),
            title = o.optString("title", id),
            subtitle = o.optString("subtitle", ""),
            description = o.optString("description", ""),
            icon = o.optString("icon", ""),
            photo = o.optString("photo", ""),
            url = o.optString("url", ""),
            owner = o.optString("owner", ""),
            status = o.optString("status", "published"),
            category = o.optString("category", ""),
            tags = stringList(o.optJSONArray("tags")),
            screenshots = stringList(o.optJSONArray("screenshots")),
            badges = badges,
            permissions = stringList(o.optJSONArray("permissions")),
            isRecommended = recommended,
            isFeatured = o.optBoolean("is_featured", false),
            installsCount = stats.optInt("installs_count", 0),
            usersCount = stats.optInt("users_count", 0),
            ratingAvg = ratingAvg,
            ratingCount = stats.optInt("rating_count", 0),
            commentsCount = stats.optInt("comments_count", 0),
            installed = viewer.optBoolean("installed", false),
            myRating = myRating,
            canInstall = viewer.optBoolean("can_install", !viewer.optBoolean("installed", false)),
            createdAt = o.optString("created_at", ""),
            miniappId = o.optString("miniapp_id", o.optString("miniappId", "")).trim().lowercase(),
            openUrl = o.optString("open_url", o.optString("openUrl", "")).trim(),
            defaultVisible = o.optBoolean("default_visible", false),
            widgetKind = o.optString("widget_kind", "").trim().lowercase()
        )
    }

    @JvmStatic
    fun parseComment(o: JSONObject): CatalogComment? {
        val text = o.optString("text", "").trim()
        if (text.isEmpty()) return null
        val rating = if (o.has("rating") && !o.isNull("rating")) o.optInt("rating", 0) else 0
        return CatalogComment(
            id = o.optString("id", ""),
            userId = o.optString("user_id", ""),
            userName = o.optString("user_name", ""),
            text = text,
            rating = rating,
            createdAt = o.optString("created_at", "")
        )
    }

    @JvmStatic
    fun parseComments(body: String): List<CatalogComment> {
        return try {
            val root = JSONObject(body)
            val arr = root.optJSONArray("comments") ?: root.optJSONArray("items") ?: JSONArray()
            val out = ArrayList<CatalogComment>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                parseComment(o)?.let { out.add(it) }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    @JvmStatic
    fun parsePage(body: String): CatalogPage? {
        return try {
            val root = JSONObject(body)
            val arr = root.optJSONArray("items") ?: return null
            val out = ArrayList<CatalogItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                parseItem(o)?.let { out.add(it) }
            }
            CatalogPage(
                items = out,
                total = root.optInt("total", out.size),
                limit = root.optInt("limit", out.size),
                offset = root.optInt("offset", 0)
            )
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun parseDetail(body: String): CatalogDetail? {
        return try {
            val root = JSONObject(body)
            val itemObj = root.optJSONObject("item") ?: return null
            val item = parseItem(itemObj) ?: return null
            val screenshots = stringList(root.optJSONArray("screenshots") ?: itemObj.optJSONArray("screenshots"))
            val arr = root.optJSONArray("comments") ?: JSONArray()
            val comments = ArrayList<CatalogComment>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                parseComment(o)?.let { comments.add(it) }
            }
            val distObj = root.optJSONObject("rating_distribution") ?: JSONObject()
            val dist = HashMap<Int, Int>()
            val keys = distObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val star = k.toIntOrNull() ?: continue
                dist[star] = distObj.optInt(k, 0)
            }
            CatalogDetail(
                item = item,
                screenshots = screenshots,
                comments = comments,
                commentsTotal = root.optInt("comments_total", comments.size),
                ratingDistribution = dist
            )
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun parseRoomApps(body: String): RoomApps? {
        return try {
            val root = JSONObject(body)
            val arr = root.optJSONArray("apps") ?: return null
            val items = ArrayList<CatalogItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                parseItem(o)?.let {
                    if (it.type == "miniapp") items.add(it)
                }
            }
            // Виджеты — отдельный список в ответе сервера. Старые серверы
            // поле не отдают, поэтому пустой массив — нормальный фолбэк.
            val widgets = ArrayList<CatalogItem>()
            val wArr = root.optJSONArray("widgets")
            if (wArr != null) {
                for (i in 0 until wArr.length()) {
                    val o = wArr.optJSONObject(i) ?: continue
                    parseItem(o)?.let {
                        if (it.type == "widget") widgets.add(it)
                    }
                }
            }
            val canManage = root.optBoolean("can_manage", false)
            RoomApps(
                apps = items,
                widgets = widgets,
                canManage = canManage,
                canManageWidgets = root.optBoolean("can_manage_widgets", canManage)
            )
        } catch (_: Exception) {
            null
        }
    }

    // ---------------- auth / identity ----------------

    private fun ownUserId(context: Context): String {
        return try {
            val jid = com.haligali.messenger.XmppManager.get(context.applicationContext)
                .ownBareJid()?.trim()?.lowercase() ?: ""
            if (jid.startsWith("null@") || jid.startsWith("@") || jid == "null") "" else jid
        } catch (_: Exception) {
            ""
        }
    }

    private fun basicAuth(context: Context): String? {
        return try {
            val xm = com.haligali.messenger.XmppManager.get(context.applicationContext)
            val user = xm.ownLocalpart()?.trim()?.lowercase() ?: ""
            val pw = xm.savedPassword() ?: ""
            if (user.isEmpty() || pw.isEmpty()) null
            else "Basic " + Base64.getEncoder().encodeToString(
                "$user:$pw".toByteArray(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    @JvmStatic
    fun queryParam(value: String?): String = URLEncoder.encode(value ?: "", "UTF-8")

    // ---------------- botfather: подписанный initData ----------------

    /**
     * Достаёт поле `initData` из ответа `POST /api/v1/miniapps/initdata`.
     * Чистая функция (без сети/Android) — проверяется JVM unit-тестами.
     * Возвращает пустую строку при невалидном JSON или отсутствии поля.
     */
    @JvmStatic
    fun parseInitData(body: String): String {
        return try {
            JSONObject(body).optString("initData", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Серверно-подписанный initData для веб-мини-приложения.
     *
     * Подпись (`hash`) считает сервер: секрет `MINIAPP_SECRET` не хранится в APK
     * (Telegram-модель — платформа подписывает, клиент лишь передаёт). Авторизация —
     * HTTP Basic с логином/паролем XMPP, как у остальных каталоговых эндпоинтов.
     *
     * Вызывается на пути открытия WebView, поэтому таймауты короткие (≤8 c):
     * при недоступности сервера возвращаем "" — вызывающий использует dev-фолбэк.
     */
    @JvmStatic
    fun fetchSignedInitData(context: Context, appId: String = ""): String {
        val auth = basicAuth(context) ?: return ""
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(BASE_PRIMARY + "/api/v1/miniapps/initdata").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("User-Agent", "Hydra-Catalog/1.0")
            conn.setRequestProperty("Authorization", auth)
            conn.doOutput = true
            val reqBody = JSONObject()
            if (appId.isNotEmpty()) reqBody.put("app_id", appId)
            conn.outputStream.use { it.write(reqBody.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) return ""
            val text = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            parseInitData(text)
        } catch (_: Exception) {
            ""
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------- transport ----------------

    /** Синхронный запрос с fallback на panel.hydrachat.online. */
    fun request(context: Context?, method: String, path: String, body: JSONObject? = null): RequestResult {
        val auth = context?.let { basicAuth(it) }
        var last = RequestResult(0, "")
        for (base in arrayOf(BASE_PRIMARY, BASE_FALLBACK)) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(base + path)
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = method
                conn.connectTimeout = 8000
                conn.readTimeout = 15000
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("User-Agent", "Hydra-Catalog/1.0")
                if (auth != null) conn.setRequestProperty("Authorization", auth)
                if (body != null && (method == "POST" || method == "PUT" || method == "PATCH")) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = if (stream != null) {
                    stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                } else ""
                last = RequestResult(code, text)
                if (code in 200..299 || code == 400 || code == 401 || code == 404 || code == 409) return last
            } catch (e: Exception) {
                last = RequestResult(0, e.message ?: "")
            } finally {
                conn?.disconnect()
            }
        }
        return last
    }

    private fun postJson(context: Context, path: String, payload: JSONObject): RequestResult {
        val uid = ownUserId(context)
        if (uid.isNotEmpty() && !payload.has("user_id")) payload.put("user_id", uid)
        return request(context, "POST", path, payload)
    }

    // ---------------- sync helpers ----------------

    /** Загрузить весь опубликованный каталог (для слияния с лентой BotsActivity). */
    @JvmStatic
    fun fetchAllSync(context: Context, limit: Int = 100): List<CatalogItem> {
        val uid = ownUserId(context)
        val q = if (uid.isNotEmpty()) "?limit=$limit&user_id=${queryParam(uid)}" else "?limit=$limit"
        val res = request(context, "GET", "/api/v1/catalog$q")
        if (res.code !in 200..299) return emptyList()
        return parsePage(res.body)?.items ?: emptyList()
    }

    /** Публичный список виджетов из dedicated API /api/v1/widgets. */
    @JvmStatic
    fun fetchWidgetsRawSync(context: Context, limit: Int = 100): RequestResult {
        val uid = ownUserId(context)
        val q = if (uid.isNotEmpty()) "?limit=$limit&user_id=${queryParam(uid)}" else "?limit=$limit"
        return request(context, "GET", "/api/v1/widgets$q")
    }

    @JvmStatic
    fun fetchWidgetsSync(context: Context, limit: Int = 100): List<CatalogItem> {
        val res = fetchWidgetsRawSync(context, limit)
        if (res.code !in 200..299) return emptyList()
        return parsePage(res.body)?.items.orEmpty().filter { it.type == "widget" }
    }

    /** Публичный каталог мини-приложений из API (type=miniapp), без landing-фолбэков. */
    @JvmStatic
    fun fetchMiniAppsRawSync(context: Context, limit: Int = 100): RequestResult {
        val uid = ownUserId(context)
        val q = if (uid.isNotEmpty()) "?type=miniapp&limit=$limit&user_id=${queryParam(uid)}"
        else "?type=miniapp&limit=$limit"
        return request(context, "GET", "/api/v1/catalog$q")
    }

    /** Приложения, добавленные в канал/группу (GET, Basic XMPP для viewer-состояния). */
    @JvmStatic
    fun fetchRoomAppsSync(context: Context, roomJid: String): RoomApps? {
        val res = request(context, "GET", "/api/v1/rooms/apps?room=${queryParam(roomJid)}")
        if (res.code !in 200..299) return null
        return parseRoomApps(res.body)
    }

    /** Добавить/убрать приложение или виджет комнаты. Сервер проверяет роль: приложения — owner/admin, виджеты — только owner. */
    @JvmStatic
    fun setRoomAppSync(context: Context, roomJid: String, itemId: String, add: Boolean): RequestResult {
        val payload = JSONObject()
            .put("room", roomJid)
            .put("item_id", itemId)
            .put("action", if (add) "add" else "remove")
        return request(context, "POST", "/api/v1/rooms/apps", payload)
    }

    // ---------------- async API ----------------

    private val main = Handler(Looper.getMainLooper())

    fun interface ItemsCallback { fun onResult(items: List<CatalogItem>) }
    fun interface DetailCallback { fun onResult(detail: CatalogDetail?) }
    fun interface CommentsCallback { fun onResult(comments: List<CatalogComment>, total: Int) }
    fun interface ActionCallback { fun onResult(ok: Boolean, body: String) }
    fun interface RatingCallback {
        fun onResult(ok: Boolean, avg: Double, count: Int)
    }

    private fun background(block: () -> Unit) {
        Thread(block, "catalog-api").start()
    }

    @JvmStatic
    fun fetchAll(context: Context, callback: ItemsCallback) {
        background {
            val items = fetchAllSync(context)
            main.post { callback.onResult(items) }
        }
    }

    @JvmStatic
    fun fetchDetail(context: Context, itemId: String, callback: DetailCallback) {
        val appCtx = context.applicationContext
        background {
            val uid = ownUserId(context)
            val q = if (uid.isNotEmpty()) "?user_id=${queryParam(uid)}" else ""
            val res = request(appCtx, "GET", "/api/v1/catalog/${queryParam(itemId)}$q")
            val detail = if (res.code in 200..299) parseDetail(res.body) else null
            main.post { callback.onResult(detail) }
        }
    }

    @JvmStatic
    fun fetchComments(context: Context, itemId: String, limit: Int, offset: Int, callback: CommentsCallback) {
        val appCtx = context.applicationContext
        background {
            val res = request(appCtx, "GET",
                "/api/v1/catalog/${queryParam(itemId)}/comments?limit=$limit&offset=$offset")
            val comments = if (res.code in 200..299) parseComments(res.body) else emptyList()
            val total = try {
                if (res.code in 200..299) JSONObject(res.body).optInt("total", comments.size) else 0
            } catch (_: Exception) { comments.size }
            main.post { callback.onResult(comments, total) }
        }
    }

    @JvmStatic
    fun install(context: Context, itemId: String, callback: ActionCallback) {
        val appCtx = context.applicationContext
        background {
            val res = postJson(appCtx, "/api/v1/catalog/${queryParam(itemId)}/install", JSONObject())
            main.post { callback.onResult(res.code in 200..299, res.body) }
        }
    }

    @JvmStatic
    fun uninstall(context: Context, itemId: String, callback: ActionCallback) {
        val appCtx = context.applicationContext
        background {
            val uid = ownUserId(context)
            val path = "/api/v1/catalog/${queryParam(itemId)}/install" +
                if (uid.isNotEmpty()) "?user_id=${queryParam(uid)}" else ""
            val res = request(appCtx, "DELETE", path)
            main.post { callback.onResult(res.code in 200..299, res.body) }
        }
    }

    @JvmStatic
    fun setRating(context: Context, itemId: String, score: Int, callback: RatingCallback) {
        val appCtx = context.applicationContext
        background {
            val body = JSONObject().put("score", score)
            val res = postJson(appCtx, "/api/v1/catalog/${queryParam(itemId)}/rating", body)
            var ok = res.code in 200..299
            var avg = -1.0
            var count = 0
            if (ok) {
                try {
                    val o = JSONObject(res.body)
                    avg = o.optDouble("rating_avg", -1.0)
                    count = o.optInt("rating_count", 0)
                } catch (_: Exception) { ok = false }
            }
            main.post { callback.onResult(ok, avg, count) }
        }
    }

    @JvmStatic
    fun addComment(context: Context, itemId: String, text: String, rating: Int, callback: ActionCallback) {
        val appCtx = context.applicationContext
        background {
            val body = JSONObject().put("text", text)
            if (rating in 1..5) body.put("rating", rating)
            val res = postJson(appCtx, "/api/v1/catalog/${queryParam(itemId)}/comments", body)
            main.post { callback.onResult(res.code in 200..299, res.body) }
        }
    }

    @JvmStatic
    fun report(context: Context, itemId: String, reason: String, callback: ActionCallback) {
        val appCtx = context.applicationContext
        background {
            val body = JSONObject().put("reason", reason)
            val res = postJson(appCtx, "/api/v1/catalog/${queryParam(itemId)}/report", body)
            main.post { callback.onResult(res.code in 200..299, res.body) }
        }
    }
}
