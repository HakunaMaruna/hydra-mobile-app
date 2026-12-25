package com.haligali.messenger.push

import android.content.Context
import android.util.Base64
import com.google.firebase.messaging.FirebaseMessaging
import com.haligali.messenger.XmppManager
import com.haligali.messenger.util.DiagLog
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Регистрация FCM-токена на панели (`/api/me/push/fcm`).
 *
 * Токен привязывается к аккаунту XMPP через HTTP Basic, как и UnifiedPush-endpoint:
 * воркер моста читает токены владельца из bridge_fcm_tokens и шлёт FCM HTTP v1
 * от имени сервисного аккаунта проекта hydra-chat-b2890.
 */
object HydraFcmRegistration {
    private const val REGISTER_URL = "https://panel.hydrachat.online/api/me/push/fcm"
    private const val UNREGISTER_URL = "https://panel.hydrachat.online/api/me/push/fcm/unregister"

    private var lastSyncedToken: String? = null
    private var lastSyncAt = 0L

    /** Вызывается из FirebaseMessagingService.onNewToken. */
    @JvmStatic
    fun onNewToken(ctx: Context, token: String) {
        val t = token.trim()
        if (t.isEmpty()) return
        HydraPushStore.saveToken(ctx, t)
        uploadAsync(ctx.applicationContext, t, force = true)
    }

    /**
     * Повторная отправка сохранённого токена при возврате на главный экран.
     * Нужна, если onNewToken сработал до логина или без сети.
     */
    @JvmStatic
    fun ensureRegistered(ctx: Context) {
        val app = ctx.applicationContext
        // Firebase инициализируется только для поддерживаемых flavor'ов (см. HydraFirebase).
        if (!HydraFirebase.isSupported(app.packageName)) return
        val saved = HydraPushStore.getToken(app)
        if (!saved.isNullOrEmpty()) {
            uploadAsync(app, saved, force = false)
            return
        }
        try {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                if (!token.isNullOrEmpty()) onNewToken(app, token)
            }
        } catch (t: Throwable) {
            DiagLog.w("PUSH", "FCM token fetch failed: $t")
        }
    }

    @JvmStatic
    fun unregister(ctx: Context) {
        val app = ctx.applicationContext
        val token = HydraPushStore.getToken(app) ?: return
        if (token.isEmpty()) return
        lastSyncedToken = null
        Thread({
            postJson(app, UNREGISTER_URL, JSONObject().put("token", token))
        }, "hydra-fcm-unreg").start()
    }

    private fun uploadAsync(ctx: Context, token: String, force: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (!force && token == lastSyncedToken && now - lastSyncAt < 10 * 60 * 1000L) return
            lastSyncedToken = token
            lastSyncAt = now
        }
        Thread({
            postJson(ctx, REGISTER_URL, JSONObject()
                .put("token", token)
                .put("appId", ctx.packageName))
        }, "hydra-fcm-reg").start()
    }

    private fun postJson(ctx: Context, endpointUrl: String, body: JSONObject) {
        try {
            val xm = XmppManager.get(ctx)
            val user = xm.ownLocalpart()
            val pw = xm.savedPassword()
            if (user.isNullOrEmpty() || pw.isNullOrEmpty()) return
            val conn = URL(endpointUrl).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.doOutput = true
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("Content-Type", "application/json")
                val basic = Base64.encodeToString(
                    "$user:$pw".toByteArray(StandardCharsets.UTF_8),
                    Base64.NO_WRAP
                )
                conn.setRequestProperty("Authorization", "Basic $basic")
                val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
                val out: OutputStream = conn.outputStream
                try {
                    out.write(bytes)
                } finally {
                    out.close()
                }
                val code = conn.responseCode
                if (code < 200 || code >= 300) {
                    DiagLog.w("PUSH", "FCM token post failed code=$code")
                    synchronized(this) { lastSyncedToken = null }
                } else {
                    DiagLog.i("PUSH", "FCM token registered")
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            DiagLog.w("PUSH", "FCM token post failed: $t")
            synchronized(this) { lastSyncedToken = null }
        }
    }
}
