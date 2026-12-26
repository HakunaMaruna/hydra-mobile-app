package com.haligali.messenger.miniapp

/**
 * Разрешения мини-приложений.
 * Песочница проверяет их перед доступом к сети/чату/хранилищу.
 */
enum class MiniAppPermission(val key: String) {
    NETWORK("network"),
    STORAGE("storage"),
    CHAT("chat"),
    // Локальный факт наличия активного VPN на устройстве (только boolean).
    // Сервер и веб-страница не получают IP, имена сетей или список приложений.
    VPN_STATUS("vpn_status");

    companion object {
        fun fromKey(key: String?): MiniAppPermission? =
            values().firstOrNull { it.key.equals(key, ignoreCase = true) }
    }
}

object MiniAppPermissions {
    fun has(manifest: MiniAppManifest?, permission: MiniAppPermission): Boolean {
        return manifest?.permissions?.contains(permission.key) == true
    }
}
