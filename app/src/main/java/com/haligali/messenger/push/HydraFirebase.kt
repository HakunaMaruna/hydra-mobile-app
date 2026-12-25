package com.haligali.messenger.push

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

/**
 * Ручная инициализация Firebase для FCM.
 *
 * Почему вручную: google-services plugin требует корректный google-services.json
 * для каждого applicationId/flavor. Конфиг есть для всех раскатываемых flavor'ов
 * (см. app/google-services.json), но глобальное применение плагина может сломать
 * сборку, поэтому FirebaseApp инициализируем явно по package name.
 */
object HydraFirebase {

    private const val TAG = "HydraFCM"

    // Значения из google-services.json (проект hydra-chat-b2890).
    private const val PROJECT_ID = "hydra-chat-b2890"
    private const val API_KEY = "AIzaSyCRyo7m07dVDtUqN2RkvYlO_I_r0wekMtg"
    private const val SENDER_ID = "933966452616"
    private const val STORAGE_BUCKET = "hydra-chat-b2890.firebasestorage.app"

    private val APP_IDS = mapOf(
        "com.haligali.messenger.hydra" to "1:933966452616:android:2511c8bea5e2a4034e8c3d",
        "com.haligali.messenger.alice" to "1:933966452616:android:83fde6716c1f3b954e8c3d",
        "com.haligali.messenger.bob" to "1:933966452616:android:401720ad2d9641fb4e8c3d",
        "com.haligali.messenger.hydrabeta" to "1:933966452616:android:c61ed161020ba38f4e8c3d"
    )

    @JvmStatic
    fun isSupported(packageName: String): Boolean = APP_IDS.containsKey(packageName)

    /** Инициализирует Firebase только для поддерживаемых package name. */
    @JvmStatic
    fun init(context: Context) {
        try {
            val app = context.applicationContext
            if (FirebaseApp.getApps(app).isNotEmpty()) return

            val appId = APP_IDS[app.packageName]
            if (appId == null) {
                Log.i(TAG, "skip Firebase init for package=${app.packageName}")
                return
            }

            val options = FirebaseOptions.Builder()
                .setProjectId(PROJECT_ID)
                .setApplicationId(appId)
                .setApiKey(API_KEY)
                .setGcmSenderId(SENDER_ID)
                .setStorageBucket(STORAGE_BUCKET)
                .build()

            FirebaseApp.initializeApp(app, options)
            Log.i(TAG, "Firebase initialized for ${app.packageName}")
        } catch (t: Throwable) {
            // FCM не должен ломать запуск приложения.
            Log.w(TAG, "Firebase init failed: ${t.message}")
        }
    }
}
