package com.haligali.messenger.push

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.haligali.messenger.XmppManager
import com.haligali.messenger.util.DiagLog
import com.haligali.messenger.util.Notifier
import org.json.JSONObject
import org.unifiedpush.android.connector.ConstantsKt.INSTANCE_DEFAULT
import org.unifiedpush.android.connector.UnifiedPush
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * UnifiedPush integration (ntfy distributor) without Google/FCM.
 *
 * The distributor gives the app a random topic URL; we register that URL at
 * the panel (`/api/me/push/unified`) with the user's XMPP Basic credentials.
 * The bridge worker posts a small JSON payload to the topic for every new
 * Telegram message, and the distributor wakes the app to show the same local
 * notification used by the XMPP path.
 */
object HydraUnifiedPush {
    private const val PREFS = "hydra_up"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_PROMPTED = "prompted"
    private const val REGISTER_URL = "https://panel.hydrachat.online/api/me/push/unified"
    private const val UNREGISTER_URL = "https://panel.hydrachat.online/api/me/push/unified/unregister"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Called from the main screen on resume. Registers with the installed
     * UnifiedPush distributor when one is available; if none is installed this
     * is a no-op and the existing foreground XMPP notifications still work.
     */
    @JvmStatic
    fun ensureRegistered(activity: Activity) {
        try {
            val ctx = activity.applicationContext
            val ack = UnifiedPush.getAckDistributor(ctx)
            val saved = UnifiedPush.getSavedDistributor(ctx)
            if (ack != null || saved != null) {
                UnifiedPush.register(ctx, INSTANCE_DEFAULT, "Hydra", null)
                syncSavedEndpoint(ctx)
                return
            }
            val distributors = UnifiedPush.getDistributors(ctx)
            if (distributors.isNullOrEmpty()) {
                return
            }
            // Single distributor (e.g. ntfy): pick it automatically. With
            // several installed, ask the system default once and remember
            // that we already prompted, so cancel does not nag every resume.
            if (distributors.size == 1) {
                UnifiedPush.saveDistributor(ctx, distributors[0])
                UnifiedPush.register(ctx, INSTANCE_DEFAULT, "Hydra", null)
                syncSavedEndpoint(ctx)
                return
            }
            if (!prefs(ctx).getBoolean(KEY_PROMPTED, false)) {
                prefs(ctx).edit().putBoolean(KEY_PROMPTED, true).apply()
                UnifiedPush.tryUseCurrentOrDefaultDistributor(ctx) { ok ->
                    try {
                        if (ok) {
                            UnifiedPush.register(ctx, INSTANCE_DEFAULT, "Hydra", null)
                            syncSavedEndpoint(ctx)
                        }
                    } catch (t: Throwable) {
                        DiagLog.w("PUSH", "UnifiedPush register failed: $t")
                    }
                }
            }
            syncSavedEndpoint(ctx)
        } catch (t: Throwable) {
            DiagLog.w("PUSH", "ensureRegistered failed: $t")
        }
    }

    @JvmStatic
    fun onNewEndpoint(ctx: Context, endpointUrl: String) {
        val url = endpointUrl.trim()
        if (url.isEmpty()) return
        try {
            prefs(ctx).edit().putString(KEY_ENDPOINT, url).apply()
        } catch (t: Throwable) {
            DiagLog.w("PUSH", "save endpoint failed: $t")
        }
        uploadAsync(ctx, url)
    }

    @JvmStatic
    fun onMessage(ctx: Context, content: ByteArray) {
        try {
            val raw = String(content, StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) return
            val obj = JSONObject(raw)
            val peer = obj.optString("peer", "").trim()
            val text = obj.optString("text", "").trim()
            if (peer.isEmpty() || text.isEmpty()) return
            val title = obj.optString("title", "").trim()
            val overrideTitle: String? = if (title.isEmpty()) null else title
            Notifier.show(ctx, peer, text, false, overrideTitle)
        } catch (t: Throwable) {
            DiagLog.w("PUSH", "UnifiedPush message parse failed: $t")
        }
    }

    @JvmStatic
    fun onUnregistered(ctx: Context) {
        val endpoint = prefs(ctx).getString(KEY_ENDPOINT, "") ?: ""
        prefs(ctx).edit().remove(KEY_ENDPOINT).apply()
        if (endpoint.isNotEmpty()) {
            Thread({
                postJson(ctx, UNREGISTER_URL, JSONObject().put("endpoint", endpoint))
            }, "hydra-up-unreg").start()
        }
    }

    @JvmStatic
    fun syncSavedEndpoint(ctx: Context) {
        val endpoint = prefs(ctx).getString(KEY_ENDPOINT, "") ?: ""
        if (endpoint.isNotEmpty()) uploadAsync(ctx, endpoint)
    }

    private fun uploadAsync(ctx: Context, endpoint: String) {
        val appCtx = ctx.applicationContext
        Thread({
            postJson(appCtx, REGISTER_URL, JSONObject()
                .put("endpoint", endpoint)
                .put("appId", appCtx.packageName))
        }, "hydra-up-reg").start()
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
                    DiagLog.w("PUSH", "UnifiedPush endpoint post failed code=$code")
                } else {
                    DiagLog.i("PUSH", "UnifiedPush endpoint registered")
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            DiagLog.w("PUSH", "UnifiedPush endpoint post failed: $t")
        }
    }
}
