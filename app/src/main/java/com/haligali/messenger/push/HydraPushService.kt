package com.haligali.messenger.push

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM service: принимает push-сигналы и обновляет токен устройства.
 *
 * Важно: сейчас это минимальная интеграция (MVP) для синхронизации room-событий.
 * Серверная отправка пушей и endpoint регистрации токена подключаются отдельно.
 */
class HydraPushService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        // Токен сохраняем локально; отправка на сервер будет добавлена при наличии backend endpoint.
        Log.i(TAG, "FCM token updated")
        HydraPushStore.saveToken(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        // data-push: используем как сигнал обновить каталог/состояние комнат.
        val type = message.data["type"].orEmpty()
        val op = message.data["op"].orEmpty()
        Log.i(TAG, "FCM message type=$type op=$op")

        // Безопасный best-effort: будим существующую логику синхронизации при следующем запуске/обновлении.
        // Конкретный обработчик room_event можно расширить после включения серверной части.
        if (type == "room_event") {
            HydraPushStore.markRoomsRefreshNeeded(applicationContext, op)
        }
    }

    companion object {
        private const val TAG = "HydraFCM"
    }
}
