package com.haligali.messenger.ui

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.R
import com.haligali.messenger.util.OmemoDeviceRepository
import com.haligali.messenger.util.OmemoSupport

/**
 * Экран управления OMEMO-устройствами текущего аккаунта.
 *
 * Зачем: пользователь должен видеть, какой device/fingerprint текущий, и
 * удалять stale-устройства (старые телефоны/переустановки), чтобы отправители
 * не шифровали на потерянные ключи.
 */
class OmemoDevicesActivity : BaseActivity() {

    private lateinit var currentView: TextView
    private lateinit var listView: ListView
    private lateinit var adapter: ArrayAdapter<String>
    private var devices: List<OmemoDeviceRepository.DeviceUi> = emptyList()
    private var selectedDeviceId: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_omemo_devices)

        currentView = findViewById(R.id.omemoCurrentDevice)
        listView = findViewById(R.id.omemoDevicesList)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_single_choice, mutableListOf())
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            selectedDeviceId = devices.getOrNull(position)?.deviceId ?: -1
        }

        findViewById<Button>(R.id.omemoRefreshBtn).setOnClickListener { loadDevices() }
        findViewById<Button>(R.id.omemoDeleteBtn).setOnClickListener { deleteSelected() }

        loadDevices()
    }

    /** Загружает список устройств в фоне, чтобы не блокировать UI. */
    private fun loadDevices() {
        val support = supportOrNull()
        currentView.text = getString(R.string.omemo_loading)
        Thread {
            val list = try {
                OmemoDeviceRepository.listOwnDevices(applicationContext, support)
            } catch (t: Throwable) {
                emptyList()
            }
            val current = list.firstOrNull { it.isCurrent } ?: OmemoDeviceRepository.currentDevice(applicationContext, support)
            runOnUiThread {
                devices = list
                selectedDeviceId = -1
                adapter.clear()
                adapter.addAll(list.map { formatDevice(it) })
                adapter.notifyDataSetChanged()
                currentView.text = if (current != null) {
                    getString(R.string.omemo_current_device, current.deviceId, current.fingerprint.ifBlank { "—" })
                } else {
                    getString(R.string.omemo_current_not_init)
                }
                if (list.isEmpty()) {
                    Toast.makeText(this, getString(R.string.omemo_list_empty), Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** Удаляет выбранное stale-устройство (кроме текущего). */
    private fun deleteSelected() {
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
        Thread {
            val result = OmemoDeviceRepository.removeOwnDevice(support, target.deviceId)
            runOnUiThread {
                result.onSuccess {
                    Toast.makeText(this, getString(R.string.omemo_deleted, target.deviceId), Toast.LENGTH_SHORT).show()
                    loadDevices()
                }.onFailure {
                    Toast.makeText(this, getString(R.string.omemo_delete_failed, it.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun supportOrNull(): OmemoSupport? = try {
        OmemoSupport.get()
    } catch (_: Throwable) {
        null
    }

    private fun formatDevice(d: OmemoDeviceRepository.DeviceUi): String {
        val mark = if (d.isCurrent) getString(R.string.omemo_this_device) else ""
        val fp = if (d.fingerprint.isBlank()) "fingerprint: —" else "fingerprint: ${d.fingerprint}"
        return "#${d.deviceId}$mark\n$fp\nstate: ${d.state}"
    }
}
