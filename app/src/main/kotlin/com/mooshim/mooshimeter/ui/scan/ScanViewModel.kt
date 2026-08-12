package com.mooshim.mooshimeter.ui.scan

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mooshim.mooshimeter.device.ConnectResult
import com.mooshim.mooshimeter.device.DiscoveredMeter
import com.mooshim.mooshimeter.device.MeterRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ScanUiState(
    val meters: List<DiscoveredMeter> = emptyList(),
    val scanning: Boolean = false,
    val needsPermission: Boolean = true,
    val bluetoothOff: Boolean = false,
    val connecting: String? = null,
    val connected: Set<String> = emptySet(),
    val status: String = "",
    val error: String? = null,
)

class ScanViewModel(
    application: Application,
    private val repository: MeterRepository,
) : AndroidViewModel(application) {

    private val _state = MutableStateFlow(ScanUiState())
    val state: StateFlow<ScanUiState> = _state.asStateFlow()

    init {
        refreshPermissionState()
        viewModelScope.launch {
            repository.sessions.collect { sessions ->
                _state.value = _state.value.copy(connected = sessions.keys)
            }
        }
        // Listing the simulated meter is what makes the app usable — and testable — with no
        // hardware present. It is a preference rather than a build flag so it can be turned
        // off once a real meter is to hand.
        viewModelScope.launch {
            repository.globalPreferences.state.collect { prefs ->
                _state.value = _state.value.copy(
                    meters = if (prefs.showSimulatedMeter) listOf(MeterRepository.SIMULATED)
                    else emptyList(),
                )
            }
        }
    }

    fun refreshPermissionState() {
        val context = getApplication<Application>()
        val granted = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

        val adapter = (context.getSystemService(BluetoothManager::class.java))?.adapter
        _state.value = _state.value.copy(
            needsPermission = !granted,
            bluetoothOff = adapter?.isEnabled == false,
            status = when {
                !granted -> "Bluetooth permission needed to scan"
                adapter == null -> "This device has no Bluetooth adapter"
                adapter.isEnabled == false -> "Bluetooth is off"
                else -> "Ready"
            },
        )
    }

    fun onPermissionResult(granted: Boolean) {
        refreshPermissionState()
        if (!granted) {
            _state.value = _state.value.copy(
                error = "Scanning needs the Bluetooth permission. The simulated meter still works without it.",
            )
        }
    }

    fun toggleScan() {
        // Real BLE scanning arrives with M2's hardware verification. Listing the simulated
        // meter unconditionally keeps every screen above this one exercisable meanwhile.
        _state.value = _state.value.copy(
            scanning = false,
            status = "No Mooshimeter hardware paired — showing the simulated meter",
        )
    }

    fun connect(meter: DiscoveredMeter, onConnected: () -> Unit) {
        if (_state.value.connecting != null) return
        _state.value = _state.value.copy(connecting = meter.address, error = null)

        viewModelScope.launch {
            when (val result = repository.connect(meter)) {
                is ConnectResult.Success -> {
                    _state.value = _state.value.copy(connecting = null)
                    onConnected()
                }

                is ConnectResult.Failed -> _state.value = _state.value.copy(
                    connecting = null,
                    error = result.reason,
                )
            }
        }
    }
}
