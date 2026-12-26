package com.haligali.messenger.miniapp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

/**
 * Локальная проверка активного VPN.
 *
 * Намеренно отдаёт только boolean: без имён сетей, IP-адресов, приложений
 * и без обращения к серверу. Разрешение ACCESS_NETWORK_STATE — обычное
 * (normal) системное разрешение, оно уже объявлено в манифесте приложения.
 */
object VpnStatus {
    @JvmStatic
    fun isActive(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm.allNetworks.any { network ->
                    val caps = cm.getNetworkCapabilities(network) ?: return@any false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
            } else {
                @Suppress("DEPRECATION")
                cm.allNetworkInfo?.any {
                    it.type == ConnectivityManager.TYPE_VPN && it.isConnected
                } == true
            }
        } catch (_: Throwable) {
            // Fail-closed: при любой ошибке считаем, что VPN не подтверждён.
            false
        }
    }
}
