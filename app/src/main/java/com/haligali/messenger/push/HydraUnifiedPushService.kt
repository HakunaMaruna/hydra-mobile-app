package com.haligali.messenger.push

import com.haligali.messenger.util.DiagLog
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/** Receives UnifiedPush events from the distributor and forwards them to HydraUnifiedPush. */
class HydraUnifiedPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        HydraUnifiedPush.onNewEndpoint(applicationContext, endpoint.url)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        HydraUnifiedPush.onMessage(applicationContext, message.content)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        DiagLog.w("PUSH", "UnifiedPush registration failed: $reason")
    }

    override fun onUnregistered(instance: String) {
        HydraUnifiedPush.onUnregistered(applicationContext)
    }
}
