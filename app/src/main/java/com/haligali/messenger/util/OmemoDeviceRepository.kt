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

            // 2) Удаляем deviceId из опубликованного OMEMO device list (PEP).
            // В Smack 4.5 у OmemoService нет публичного publishDeviceIds,
            // поэтому публикуем урезанный OmemoDeviceListElement через
            // PepManager. LeafNode/publisher берём из приватного поля
            // pepManager менеджера — это единственный способ без доступа к
            // package-private API Smack.
            val removedFromList = runCatching {
                val ids = (runCatching { m.getDevicesOf(ownJid) }.getOrNull() ?: emptySet())
                    .mapNotNull { runCatching { it.deviceId }.getOrNull() }
                    .toMutableSet()
                if (ownId > 0) ids.add(ownId)
                ids.remove(deviceId)
                val pep = m.javaClass.getDeclaredField("pepManager")
                    .apply { isAccessible = true }.get(m) ?: return@runCatching false
                val element = org.jivesoftware.smackx.omemo.element.OmemoDeviceListElement_VAxolotl(ids)
                val item = org.jivesoftware.smackx.pubsub.PayloadItem(element)
                val publish = pep.javaClass.getMethod(
                    "publish",
                    String::class.java,
                    org.jivesoftware.smackx.pubsub.Item::class.java
                )
                publish.invoke(
                    pep,
                    org.jivesoftware.smackx.omemo.util.OmemoConstants.PEP_NODE_DEVICE_LIST,
                    item
                )
                true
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
        // Прямой API Smack 4.5: getOwnFingerprint() — тот же вызов, что
        // использует OmemoSupport.ownFingerprint() на экране профиля.
        m.ownFingerprint?.toString().orEmpty()
    }.getOrDefault("")

    private fun fingerprintOf(m: OmemoManager, device: OmemoDevice): String = runCatching {
        // Прямой API Smack 4.5: getFingerprint(OmemoDevice). Раньше здесь
        // искали несуществующий метод сервиса с 2 аргументами, поэтому у всех
        // устройств показывалось "—".
        m.getFingerprint(device)?.toString().orEmpty()
    }.getOrDefault("")
}
