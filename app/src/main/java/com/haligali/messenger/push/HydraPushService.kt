package com.haligali.messenger.push

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.haligali.messenger.util.Notifier

/**
 * FCM service: регистрирует токен на панели и показывает уведомления
 * по data-push от сервера (те же поля, что и UnifiedPush: peer/title/text/id).
 */
class HydraPushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i(TAG, "FCM token updated")
        HydraFcmRegistration.onNewToken(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        val type = data["type"].orEmpty()
        val op = data["op"].orEmpty()
        Log.i(TAG, "FCM message type=$type op=$op fields=${data.keys}")

        val peer = data["peer"].orEmpty().trim()
        val text = data["text"].orEmpty().trim()
        if (peer.isNotEmpty() && text.isNotEmpty()) {
            val title = data["title"].orEmpty().trim()
            try {
                Notifier.show(applicationContext, peer, text, false, title.ifEmpty { null })
            } catch (t: Throwable) {
                Log.w(TAG, "FCM notification failed: $t")
            }
        }
        // Сигнал на сверку каталога комнат при следующем открытии чатов.
        if (type == "room_event" || peer.isNotEmpty()) {
            HydraPushStore.markRoomsRefreshNeeded(applicationContext, op.ifEmpty { null })
        }
    }

    companion object {
        private const val TAG = "HydraFCM"
    }
}
