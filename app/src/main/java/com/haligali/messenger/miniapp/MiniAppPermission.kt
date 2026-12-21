package com.haligali.messenger.miniapp

/**
 * Разрешения мини-приложений.
 * Песочница проверяет их перед доступом к сети/чату/хранилищу.
 */
enum class MiniAppPermission(val key: String) {
    NETWORK("network"),
    STORAGE("storage"),
    CHAT("chat")
}

object MiniAppPermissions {
    fun has(manifest: MiniAppManifest?, permission: MiniAppPermission): Boolean {
        return manifest?.permissions?.contains(permission.key) == true
    }
}
