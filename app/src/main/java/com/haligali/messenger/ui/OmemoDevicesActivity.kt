package com.haligali.messenger.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.haligali.messenger.R
import com.haligali.messenger.util.OmemoDeviceRepository
import com.haligali.messenger.util.OmemoSupport
import com.haligali.messenger.util.OmemoTrustStore

/**
 * Экран управления OMEMO-устройствами текущего аккаунта.
 *
 * Зачем: пользователь должен видеть, какой device/fingerprint текущий, и
 * удалять stale-устройства (старые телефоны/переустановки), чтобы отправители
 * не шифровали на потерянные ключи.
 */
class OmemoDevicesActivity : BaseActivity() {

    private lateinit var currentTitle: TextView
    private lateinit var currentStatus: TextView
    private lateinit var currentFingerprint: TextView
    private lateinit var currentDivider: View
    private lateinit var fingerprintBlock: View
    private lateinit var copyFingerprint: View
    private lateinit var devicesCount: TextView
    private lateinit var loadingView: ProgressBar
    private lateinit var emptyView: TextView
    private lateinit var devicesContainer: LinearLayout
    private lateinit var selectHint: TextView
    private lateinit var deleteBtn: Button
    private lateinit var refreshBtn: ImageButton

    private var devices: List<OmemoDeviceRepository.DeviceUi> = emptyList()
    private var currentDevice: OmemoDeviceRepository.DeviceUi? = null
    private var selectedDeviceId: Int = -1
    private var loadingNow: Boolean = false
    private var deleting: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_omemo_devices)

        currentTitle = findViewById(R.id.omemoCurrentTitle)
        currentStatus = findViewById(R.id.omemoCurrentStatus)
        currentFingerprint = findViewById(R.id.omemoCurrentFingerprint)
        currentDivider = findViewById(R.id.omemoCurrentDivider)
        fingerprintBlock = findViewById(R.id.omemoFingerprintBlock)
        copyFingerprint = findViewById(R.id.omemoCopyFp)
        devicesCount = findViewById(R.id.omemoDevicesCount)
        loadingView = findViewById(R.id.omemoLoading)
        emptyView = findViewById(R.id.omemoEmpty)
        devicesContainer = findViewById(R.id.omemoDevicesContainer)
        selectHint = findViewById(R.id.omemoSelectHint)
        deleteBtn = findViewById(R.id.omemoDeleteBtn)
        refreshBtn = findViewById(R.id.omemoRefreshBtn)

        findViewById<ImageButton>(R.id.back).setOnClickListener { finish() }
        refreshBtn.setOnClickListener {
            if (!loadingNow && !deleting) loadDevices()
        }
        copyFingerprint.setOnClickListener { copyCurrentFingerprint() }
        deleteBtn.setOnClickListener { deleteSelected() }

        renderAll()
        loadDevices()
    }

    /** Загружает список устройств в фоне, чтобы не блокировать UI. */
    private fun loadDevices() {
        if (loadingNow) return
        loadingNow = true
        renderAll()
        Thread {
            val support = supportOrNull()
            val list = try {
                OmemoDeviceRepository.listOwnDevices(applicationContext, support)
            } catch (t: Throwable) {
                emptyList()
            }
            val current = try {
                list.firstOrNull { it.isCurrent } ?: OmemoDeviceRepository.currentDevice(applicationContext, support)
            } catch (t: Throwable) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                loadingNow = false
                devices = list
                currentDevice = current
                selectedDeviceId = -1
                renderAll()
            }
        }.start()
    }

    /** Полностью перерисовывает экран из текущего состояния (список маленький). */
    private fun renderAll() {
        loadingView.visibility = if (loadingNow) View.VISIBLE else View.GONE
        devicesCount.text = devices.size.toString()
        bindCurrentCard(currentDevice)
        bindDeviceRows()
        emptyView.visibility = if (!loadingNow && devices.isEmpty()) View.VISIBLE else View.GONE
        devicesContainer.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
        updateDeleteButton()
    }

    private fun bindCurrentCard(current: OmemoDeviceRepository.DeviceUi?) {
        if (current == null) {
            currentTitle.text = getString(R.string.omemo_current_none)
            currentStatus.text = getString(if (loadingNow) R.string.omemo_loading else R.string.omemo_current_none_hint)
            currentDivider.visibility = View.GONE
            fingerprintBlock.visibility = View.GONE
            return
        }
        currentTitle.text = getString(R.string.omemo_current_title, current.deviceId)
        currentStatus.text = getString(R.string.omemo_current_active)
        currentDivider.visibility = View.VISIBLE
        fingerprintBlock.visibility = View.VISIBLE
        val fp = current.fingerprint.trim()
        currentFingerprint.text = if (fp.isEmpty()) {
            getString(R.string.omemo_fingerprint_unavailable)
        } else {
            formatFingerprint(fp, groupsPerLine = 4)
        }
        copyFingerprint.visibility = if (fp.isEmpty()) View.GONE else View.VISIBLE
        copyFingerprint.tag = fp
    }

    private fun bindDeviceRows() {
        devicesContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (device in devices) {
            val row = inflater.inflate(R.layout.item_omemo_device, devicesContainer, false)
            row.tag = device.deviceId

            val title = row.findViewById<TextView>(R.id.omemoDeviceTitle)
            val badge = row.findViewById<TextView>(R.id.omemoDeviceBadge)
            val state = row.findViewById<TextView>(R.id.omemoDeviceState)
            val fingerprint = row.findViewById<TextView>(R.id.omemoDeviceFingerprint)
            val check = row.findViewById<ImageView>(R.id.omemoDeviceCheck)

            title.text = getString(R.string.omemo_current_title, device.deviceId)
            badge.visibility = if (device.isCurrent) View.VISIBLE else View.GONE
            check.visibility = if (device.isCurrent) View.INVISIBLE else View.VISIBLE
            check.setImageResource(if (device.deviceId == selectedDeviceId) R.drawable.ic_check_circle_on else R.drawable.ic_check_circle_off)
            row.isSelected = !device.isCurrent && device.deviceId == selectedDeviceId

            when (device.state) {
                OmemoTrustStore.STATE_VERIFIED -> {
                    state.setText(R.string.key_verification_verified)
                    state.setTextColor(ContextCompat.getColor(this, R.color.hg_primary_text))
                }
                OmemoTrustStore.STATE_CHANGED -> {
                    state.setText(R.string.omemo_state_changed)
                    state.setTextColor(ContextCompat.getColor(this, R.color.hg_danger_text))
                }
                else -> {
                    state.setText(R.string.key_verification_unverified)
                    state.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                }
            }

            val fp = device.fingerprint.trim()
            fingerprint.text = if (fp.isEmpty()) {
                getString(R.string.omemo_fingerprint_unavailable)
            } else {
                formatFingerprint(fp, groupsPerLine = 4)
            }
            fingerprint.setTextColor(
                ContextCompat.getColor(this, if (fp.isEmpty()) R.color.text_tertiary else R.color.text_secondary)
            )

            row.setOnClickListener {
                if (device.isCurrent || loadingNow || deleting) return@setOnClickListener
                selectedDeviceId = if (selectedDeviceId == device.deviceId) -1 else device.deviceId
                updateSelection()
            }
            devicesContainer.addView(row)
        }
    }

    private fun updateSelection() {
        for (i in 0 until devicesContainer.childCount) {
            val row = devicesContainer.getChildAt(i)
            val id = row.tag as? Int ?: continue
            val device = devices.firstOrNull { it.deviceId == id } ?: continue
            val selected = !device.isCurrent && id == selectedDeviceId
            row.isSelected = selected
            val check = row.findViewById<ImageView>(R.id.omemoDeviceCheck)
            if (!device.isCurrent) {
                check.setImageResource(if (selected) R.drawable.ic_check_circle_on else R.drawable.ic_check_circle_off)
            }
        }
        updateDeleteButton()
    }

    private fun updateDeleteButton() {
        val target = devices.firstOrNull { it.deviceId == selectedDeviceId && !it.isCurrent }
        val canDelete = target != null && !loadingNow && !deleting
        deleteBtn.isEnabled = canDelete
        deleteBtn.alpha = if (canDelete) 1f else 0.45f
        deleteBtn.text = when {
            deleting -> getString(R.string.omemo_deleting)
            target != null -> getString(R.string.omemo_delete_device, target.deviceId)
            else -> getString(R.string.omemo_delete_selected)
        }
        selectHint.visibility = if (target == null && !loadingNow && !deleting) View.VISIBLE else View.GONE
    }

    /** Удаляет выбранное stale-устройство (кроме текущего). */
    private fun deleteSelected() {
        if (deleting) return
        val target = devices.firstOrNull { it.deviceId == selectedDeviceId }
        if (target == null) {
            Toast.makeText(this, getString(R.string.omemo_select_device), Toast.LENGTH_SHORT).show()
            return
        }
        if (target.isCurrent) {
            Toast.makeText(this, getString(R.string.omemo_cannot_delete_current), Toast.LENGTH_SHORT).show()
            return
        }

        val support = supportOrNull()
        deleting = true
        updateDeleteButton()
        refreshBtn.isEnabled = false
        Thread {
            val result = OmemoDeviceRepository.removeOwnDevice(support, target.deviceId)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                deleting = false
                refreshBtn.isEnabled = true
                result.onSuccess {
                    Toast.makeText(this, getString(R.string.omemo_deleted, target.deviceId), Toast.LENGTH_SHORT).show()
                    loadDevices()
                }.onFailure {
                    updateDeleteButton()
                    Toast.makeText(this, getString(R.string.omemo_delete_failed, it.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun copyCurrentFingerprint() {
        val fp = copyFingerprint.tag as? String ?: return
        if (fp.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("OMEMO fingerprint", fp))
        Toast.makeText(this, getString(R.string.omemo_fingerprint_copied), Toast.LENGTH_SHORT).show()
    }

    private fun supportOrNull(): OmemoSupport? = try {
        OmemoSupport.get()
    } catch (_: Throwable) {
        null
    }

    /** Группирует hex-отпечаток по 8 символов для читаемости на узком экране. */
    private fun formatFingerprint(raw: String, groupsPerLine: Int): String {
        val cleaned = raw.trim().lowercase().replace(" ", "").replace(":", "")
        if (cleaned.length < 16 || !cleaned.all { it in '0'..'9' || it in 'a'..'f' }) return raw
        val groups = cleaned.chunked(8)
        return groups.chunked(groupsPerLine).joinToString("\n") { it.joinToString(" ") }
    }
}
