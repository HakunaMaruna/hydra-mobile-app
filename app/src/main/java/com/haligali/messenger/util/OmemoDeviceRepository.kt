package com.haligali.messenger.util

import android.content.Context
import org.jivesoftware.smackx.omemo.OmemoManager
import org.jivesoftware.smackx.omemo.internal.OmemoDevice
import com.haligali.messenger.R
import com.haligali.messenger.util.Str;

/**
 * Чтение/обслуживание OMEMO-устройств текущего аккаунта.
 *
 * Нужен для экрана "Устройства OMEMO": показать текущий device, fingerprint и
 * помочь удалить stale-устройства из собственного device list (чтобы отправители
 * перестали шифровать на старые ключи).
 *
 * Важно: destructive-операции делаем только для НЕ текущего устройства.
 */
object OmemoDeviceRepository {

    /** Данные устройства для UI. */
    data class DeviceUi(
        val jid: String,
        val deviceId: Int,
        val fingerprint: String,
        val state: String,
        val isCurrent: Boolean,
    )

    /** Текущее устройство (даже если список устройств получить не удалось). */
    fun currentDevice(ctx: Context?, support: OmemoSupport?): DeviceUi? {
        val m = managerOrNull(support) ?: return null
        val jid = runCatching { m.ownJid?.toString().orEmpty() }.getOrDefault("")
        val id = runCatching { m.deviceId }.getOrNull() ?: return null
        if (id <= 0) return null
        val fp = ownFingerprint(m)
        val state = if (ctx != null && jid.isNotBlank()) {
            OmemoTrustStore.observe(ctx, jid, id, fp)
        } else {
            OmemoTrustStore.STATE_UNVERIFIED
        }
        return DeviceUi(jid = jid, deviceId = id, fingerprint = fp, state = state, isCurrent = true)
    }

    /** Список собственных OMEMO-устройств (включая текущее). */
    fun listOwnDevices(ctx: Context?, support: OmemoSupport?): List<DeviceUi> {
        val m = managerOrNull(support) ?: return emptyList()
        val ownJid = runCatching { m.ownJid }.getOrNull() ?: return emptyList()
        val ownId = runCatching { m.deviceId }.getOrNull() ?: -1
        val ownJidStr = ownJid.toString()

        // Обновляем device list с сервера, чтобы не показывать совсем stale-кэш.
        runCatching { m.requestDeviceListUpdateFor(ownJid) }

        val active: Set<OmemoDevice> = runCatching { m.getDevicesOf(ownJid) }.getOrDefault(emptySet())
        val out = linkedMapOf<Int, DeviceUi>()

        for (d in active) {
            val id = runCatching { d.deviceId }.getOrNull() ?: continue
            val fp = fingerprintOf(m, d)
            val state = if (ctx != null) OmemoTrustStore.observe(ctx, ownJidStr, id, fp) else OmemoTrustStore.STATE_UNVERIFIED
            out[id] = DeviceUi(
                jid = ownJidStr,
                deviceId = id,
                fingerprint = fp,
                state = state,
                isCurrent = id == ownId,
            )
        }

        // Текущее устройство показываем всегда, даже если его нет в active-списке.
        if (ownId > 0 && !out.containsKey(ownId)) {
            val fp = ownFingerprint(m)
            val state = if (ctx != null) OmemoTrustStore.observe(ctx, ownJidStr, ownId, fp) else OmemoTrustStore.STATE_UNVERIFIED
            out[ownId] = DeviceUi(ownJidStr, ownId, fp, state, isCurrent = true)
        }

        return out.values.sortedWith(compareByDescending<DeviceUi> { it.isCurrent }.thenBy { it.deviceId })
    }

    /**
     * Удалить stale-устройство из собственного device list.
     *
     * Возвращает true, если команда выполнена без исключения. Текущее устройство
     * удалять запрещено.
     */
    fun removeOwnDevice(support: OmemoSupport?, deviceId: Int): kotlin.Result<Unit> {
        val m = managerOrNull(support) ?: return kotlin.Result.failure(IllegalStateException(com.haligali.messenger.util.Str.get(R.string.omemo_err_not_init)))
        val ownJid = runCatching { m.ownJid }.getOrNull()
            ?: return kotlin.Result.failure(IllegalStateException(com.haligali.messenger.util.Str.get(R.string.omemo_err_no_jid)))
        val ownId = runCatching { m.deviceId }.getOrNull() ?: -1
        if (deviceId <= 0) return kotlin.Result.failure(IllegalArgumentException(com.haligali.messenger.util.Str.get(R.string.omemo_err_bad_device_id)))
        if (deviceId == ownId) return kotlin.Result.failure(IllegalArgumentException(com.haligali.messenger.util.Str.get(R.string.omemo_cannot_delete_current)))

        return runCatching {
            // Пытаемся удалить устройство из собственного devicelist.
            // Smack API отличается между версиями, поэтому используем reflection.
            val device = OmemoDevice(ownJid, deviceId)

            // 1) Локальная очистка состояния устройства (если доступно).
            runCatching {
                val purge = m.javaClass.methods.firstOrNull { it.name == "purgeDevice" && it.parameterCount == 1 }
                purge?.invoke(m, device)
            }

            // 2) Удаляем deviceId из опубликованного device list (основное действие).
            val removedFromList = runCatching {
                val svc = m.javaClass.methods.firstOrNull { it.name == "getOmemoService" && it.parameterCount == 0 }?.invoke(m)
                if (svc != null) {
                    val publish = svc.javaClass.methods.firstOrNull {
                        it.name == "publishDeviceIds" && it.parameterCount == 3
                    }
                    val getIds = svc.javaClass.methods.firstOrNull {
                        it.name == "getActiveDeviceIds" && it.parameterCount == 2
                    }
                    if (publish != null && getIds != null) {
                        @Suppress("UNCHECKED_CAST")
                        val ids = (getIds.invoke(svc, m, ownJid) as? MutableSet<Int>)?.toMutableSet()
                            ?: mutableSetOf<Int>()
                        ids.remove(deviceId)
                        publish.invoke(svc, m, ownJid, ids)
                        true
                    } else false
                } else false
            }.getOrDefault(false)

            // 3) Fallback: хотя бы обновим публикацию текущего устройства.
            runCatching { m.javaClass.methods.firstOrNull { it.name == "publishDeviceIdIfNeeded" && it.parameterCount == 0 }?.invoke(m) }
            runCatching { m.requestDeviceListUpdateFor(ownJid) }

            if (!removedFromList) {
                // Не маскируем: локальная чистка могла пройти, но devicelist мог не обновиться.
                // Вызывающий код покажет ошибку/предупреждение.
                throw IllegalStateException(com.haligali.messenger.util.Str.get(R.string.omemo_err_update_failed))
            }
        }
    }

    /** Обновить собственный device list с сервера. */
    fun refreshOwnDevices(support: OmemoSupport?): kotlin.Result<Unit> {
        val m = managerOrNull(support) ?: return kotlin.Result.failure(IllegalStateException(com.haligali.messenger.util.Str.get(R.string.omemo_err_not_init)))
        return runCatching {
            val own = m.ownJid ?: error(com.haligali.messenger.util.Str.get(R.string.omemo_err_no_jid))
            m.requestDeviceListUpdateFor(own)
        }
    }

    private fun managerOrNull(support: OmemoSupport?): OmemoManager? = try { support?.manager() } catch (_: Throwable) { null }

    private fun ownFingerprint(m: OmemoManager): String = runCatching {
        // Smack 4.4+: getOwnFingerprint(); fallback to empty if unavailable.
        val method = m.javaClass.methods.firstOrNull { it.name == "getOwnFingerprint" && it.parameterCount == 0 }
        val fp = method?.invoke(m)
        fp?.toString().orEmpty()
    }.getOrDefault("")

    private fun fingerprintOf(m: OmemoManager, device: OmemoDevice): String = runCatching {
        // Пытаемся получить fingerprint через OmemoService store backend, если доступно.
        val service = runCatching { m.javaClass.getMethod("getService").invoke(m) }.getOrNull()
            ?: runCatching { m.javaClass.getDeclaredField("service").apply { isAccessible = true }.get(m) }.getOrNull()
        if (service == null) return ""
        val method = service.javaClass.methods.firstOrNull {
            it.name == "getFingerprint" && it.parameterCount == 2
        }
        val fp = method?.invoke(service, m, device)
        fp?.toString().orEmpty()
    }.getOrDefault("")
}
