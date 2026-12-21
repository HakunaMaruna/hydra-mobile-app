package com.haligali.messenger.push

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

/**
 * Ручная инициализация Firebase для FCM.
 *
 * Почему вручную: google-services plugin требует корректный google-services.json
 * для каждого applicationId/flavor. У нас он есть для hydra, но alice/bob имеют
 * другие package name; глобальное применение плагина может сломать их сборку.
 * Поэтому FirebaseApp инициализируем только там, где конфиг подходит.
 */
object HydraFirebase {

    private const val TAG = "HydraFCM"

    // Значения из google-services.json (Hydra flavor).
    private const val PROJECT_ID = "hydra-chat-b2890"
    private const val APP_ID = "1:933966452616:android:2511c8bea5e2a4034e8c3d"
    private const val API_KEY = "AIzaSyCRyo7m07dVDtUqN2RkvYlO_I_r0wekMtg"
    private const val SENDER_ID = "933966452616"
    private const val STORAGE_BUCKET = "hydra-chat-b2890.firebasestorage.app"
    private const val HYDRA_PACKAGE = "com.haligali.messenger.hydra"

    /** Инициализирует Firebase только для поддерживаемого package name. */
    @JvmStatic
    fun init(context: Context) {
        try {
            val app = context.applicationContext
            if (FirebaseApp.getApps(app).isNotEmpty()) return

            // Не инициализируем для flavor'ов, которым этот конфиг не подходит.
            if (app.packageName != HYDRA_PACKAGE) {
                Log.i(TAG, "skip Firebase init for package=${app.packageName}")
                return
            }

            val options = FirebaseOptions.Builder()
                .setProjectId(PROJECT_ID)
                .setApplicationId(APP_ID)
                .setApiKey(API_KEY)
                .setGcmSenderId(SENDER_ID)
                .setStorageBucket(STORAGE_BUCKET)
                .build()

            FirebaseApp.initializeApp(app, options)
            Log.i(TAG, "Firebase initialized")
        } catch (t: Throwable) {
            // FCM не должен ломать запуск приложения.
            Log.w(TAG, "Firebase init failed: ${t.message}")
        }
    }
}
