package com.haligali.messenger.push

import android.content.Context

/**
 * Локальное хранилище FCM-состояния.
 *
 * Храним token и флаг "нужно обновить комнаты", чтобы серверный push мог
 * безопасно триггерить синхронизацию даже без полной backend-интеграции.
 */
object HydraPushStore {
    private const val PREFS = "hydra_fcm"
    private const val KEY_TOKEN = "token"
    private const val KEY_ROOMS_REFRESH_NEEDED = "rooms_refresh_needed"
    private const val KEY_LAST_ROOM_OP = "last_room_op"

    @JvmStatic
    fun saveToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_TOKEN, token).apply()
    }

    @JvmStatic
    fun getToken(context: Context): String? = prefs(context).getString(KEY_TOKEN, null)

    /** Помечаем, что пришёл room-event и каталогу нужна сверка. */
    @JvmStatic
    fun markRoomsRefreshNeeded(context: Context, op: String?) {
        prefs(context).edit()
            .putBoolean(KEY_ROOMS_REFRESH_NEEDED, true)
            .putString(KEY_LAST_ROOM_OP, op ?: "")
            .apply()
    }

    @JvmStatic
    fun consumeRoomsRefreshNeeded(context: Context): Boolean {
        val p = prefs(context)
        val needed = p.getBoolean(KEY_ROOMS_REFRESH_NEEDED, false)
        if (needed) p.edit().putBoolean(KEY_ROOMS_REFRESH_NEEDED, false).apply()
        return needed
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
