package com.mooshim.mooshimeter.ui.scan

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mooshim.mooshimeter.ble.BleScanner
import com.mooshim.mooshimeter.ble.ScanEvent
import com.mooshim.mooshimeter.ble.Sighting
import com.mooshim.mooshimeter.device.ConnectResult
import com.mooshim.mooshimeter.device.DiscoveredMeter
import com.mooshim.mooshimeter.device.MeterRepository
import kotlinx.coroutines.Job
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

    private val scanner = BleScanner(application)

    private val _state = MutableStateFlow(ScanUiState())
    val state: StateFlow<ScanUiState> = _state.asStateFlow()

    /** Live sightings, newest reading per address, in the order first seen. */
    private val sightings = LinkedHashMap<String, DiscoveredMeter>()

    private var scanJob: Job? = null
    private var showSimulated = true
    private var showAllDevices = false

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
                val diagnosticChanged = showAllDevices != prefs.showAllBleDevices
                showSimulated = prefs.showSimulatedMeter
                showAllDevices = prefs.showAllBleDevices
                if (diagnosticChanged && scanJob != null) {
                    // The filter is set when the scan starts, so an in-flight scan has to be
                    // restarted for the new setting to mean anything.
                    stopScan()
                    startScan()
                } else {
                    publish()
                }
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
                _state.value.scanning -> scanningStatus()
                else -> "Ready"
            },
        )
    }

    fun onPermissionResult(granted: Boolean) {
        refreshPermissionState()
        if (granted) {
            startScan()
        } else {
            _state.value = _state.value.copy(
                error = "Scanning needs the Bluetooth permission. The simulated meter still works without it.",
            )
        }
    }

    fun toggleScan() {
        if (scanJob != null) stopScan() else startScan()
    }

    private fun startScan() {
        if (scanJob != null || _state.value.needsPermission) return
        _state.value = _state.value.copy(error = null, scanning = true, status = scanningStatus())

        scanJob = viewModelScope.launch {
            scanner.scan(includeNonMeters = showAllDevices).collect { event ->
                when (event) {
                    is ScanEvent.Seen -> onSighting(event.sighting)
                    // Terminal: the scanner closes the flow straight after, so the collect
                    // below simply returns and markStopped() tidies up.
                    is ScanEvent.Failed -> _state.value = _state.value.copy(error = event.reason)
                }
            }
            markStopped()
        }
    }

    private fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        markStopped()
    }

    private fun markStopped() {
        scanJob = null
        _state.value = _state.value.copy(
            scanning = false,
            status = when {
                _state.value.needsPermission -> "Bluetooth permission needed to scan"
                sightings.isEmpty() -> "Ready"
                else -> "Stopped — ${sightings.size} device(s) found"
            },
        )
    }

    private fun onSighting(sighting: Sighting) {
        sightings[sighting.address] = DiscoveredMeter(
            address = sighting.address,
            name = sighting.name,
            rssi = sighting.rssi,
            buildTime = sighting.buildTime,
            simulated = false,
            isMeter = sighting.isMeter,
            oadMode = sighting.oadMode,
        )
        publish()
    }

    /**
     * Rebuilds the visible list, in the order devices were first seen.
     *
     * Deliberately not sorted by signal strength, tempting though that is: RSSI updates several
     * times a second, so a sorted list reshuffles under the user's finger and they tap the
     * wrong device. Verified the hard way on a Pixel 8a with sixteen devices in range.
     */
    private fun publish() {
        val found = sightings.values.toList()
        val simulated = if (showSimulated) listOf(MeterRepository.SIMULATED) else emptyList()
        _state.value = _state.value.copy(
            meters = simulated + found,
            status = if (_state.value.scanning) scanningStatus() else _state.value.status,
        )
    }

    private fun scanningStatus(): String = when {
        showAllDevices -> "Scanning — showing every Bluetooth LE device"
        else -> "Scanning for Mooshimeters"
    }

    fun connect(meter: DiscoveredMeter, onConnected: () -> Unit) {
        if (_state.value.connecting != null) return
        // The stack copes badly with a link setup while a scan is running, which the original
        // also handled by stopping discovery first (PeripheralWrapper.java:272-275).
        stopScan()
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
