package com.mooshim.mooshimeter.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** One advertisement, already parsed. */
data class Sighting(
    val address: String,
    val name: String,
    val rssi: Int,
    val buildTime: Int?,
    /** The advertisement carried the meter's service UUID. */
    val isMeter: Boolean,
    /** The meter is in its bootloader, so the measurement service is not there to connect to. */
    val oadMode: Boolean,
)

sealed interface ScanEvent {
    data class Seen(val sighting: Sighting) : ScanEvent

    /** Scanning could not start, or the stack gave up on it. Terminal: the flow then completes. */
    data class Failed(val reason: String) : ScanEvent
}

/**
 * BLE discovery, as a cold flow: collect to scan, cancel to stop.
 *
 * Two departures from `FilteredScanCallback` (legacy-app common/FilteredScanCallback.java):
 *
 *  - It uses `BluetoothLeScanner` with a real [ScanFilter] rather than the deprecated
 *    `BluetoothAdapter.startLeScan`, whose UUID filtering was broken enough in 2016 that the
 *    original gave up on it ("FIXME: Android doesn't seem to be filtering devices correctly
 *    based on UUIDs", :21) and matched every advertisement in software. Filtering in the stack
 *    is both correct now and much cheaper, since unmatched advertisements never wake the app.
 *  - Advertisement bytes are still walked by hand, but only for the build time — see
 *    [ScanRecordParser]. Service UUIDs come from the platform's own parse, cross-checked
 *    against ours.
 *
 * [includeNonMeters] drops the filter and reports everything the radio hears. It is the
 * diagnostic behind the "Show all Bluetooth LE devices" setting: if a meter is powered up and
 * still does not appear, that answers in one tap whether the meter is advertising at all,
 * whether it is in OAD mode, and whether the service UUID is in its advertisement — which is
 * otherwise a question only the developer can answer.
 */
class BleScanner(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun scan(includeNonMeters: Boolean = false): Flow<ScanEvent> = callbackFlow {
        // Diagnostic mode logs each address's raw advertisement once. Once, because a beacon
        // repeats several times a second and would drown the log; and raw, because when a meter
        // does not appear the first question is always what it actually advertised.
        val logged = mutableSetOf<String>()

        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            trySend(ScanEvent.Failed("This device has no Bluetooth adapter"))
            close()
            return@callbackFlow
        }
        if (!adapter.isEnabled) {
            trySend(ScanEvent.Failed("Bluetooth is off"))
            close()
            return@callbackFlow
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            trySend(ScanEvent.Failed("Bluetooth is not ready to scan"))
            close()
            return@callbackFlow
        }

        fun report(result: ScanResult) {
            val sighting = result.toSighting()
            if (includeNonMeters && logged.add(sighting.address)) {
                Log.d(
                    TAG,
                    "${sighting.address} ${sighting.name}: meter=${sighting.isMeter} " +
                        "buildTime=${sighting.buildTime} " +
                        "record=${result.scanRecord?.bytes?.toHex()}",
                )
            }
            trySend(ScanEvent.Seen(sighting))
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                report(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { report(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "Scan failed, error $errorCode")
                trySend(ScanEvent.Failed(describeScanFailure(errorCode)))
                close()
            }
        }

        // Only legacy advertisements: the meter is a TI CC2540-class part and does not use
        // extended advertising, so asking for it would be pure battery cost. That is the
        // ScanSettings default, and left explicit here because it is a real decision.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setLegacy(true)
            .build()

        // Null, not an empty list: an empty filter list is rejected by some stacks.
        val filters = when {
            includeNonMeters -> null
            else -> listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(MeterGatt.METER_SERVICE))
                    .build(),
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(MeterGatt.OAD_SERVICE))
                    .build(),
            )
        }

        try {
            scanner.startScan(filters, settings, callback)
        } catch (e: SecurityException) {
            // BLUETOOTH_SCAN revoked between the permission check and here.
            trySend(ScanEvent.Failed("Scanning needs the Bluetooth permission"))
            close()
            return@callbackFlow
        } catch (e: IllegalStateException) {
            // Bluetooth switched off in the same window.
            trySend(ScanEvent.Failed("Bluetooth is off"))
            close()
            return@callbackFlow
        }

        awaitClose {
            runCatching { scanner.stopScan(callback) }
                .onFailure { Log.w(TAG, "stopScan failed", it) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun ScanResult.toSighting(): Sighting {
        val record = scanRecord
        // The platform's parse for UUIDs; ours only for the build time, which the platform
        // cannot give us. Both are consulted so a UUID present in the raw bytes but missed by
        // the platform still shows up in diagnostic mode.
        val parsed = record?.bytes?.let { ScanRecordParser.parse(it) }
        val platformUuids = record?.serviceUuids.orEmpty().map { it.uuid }
        val uuids = platformUuids + parsed?.serviceUuids.orEmpty()

        return Sighting(
            address = device.address,
            // deviceName comes from the advertisement, so unlike device.name it needs no
            // BLUETOOTH_CONNECT and no bonding.
            name = record?.deviceName?.takeIf { it.isNotBlank() } ?: "Unnamed device",
            rssi = rssi,
            buildTime = parsed?.buildTime,
            isMeter = MeterGatt.METER_SERVICE in uuids || MeterGatt.OAD_SERVICE in uuids,
            oadMode = MeterGatt.OAD_SERVICE in uuids && MeterGatt.METER_SERVICE !in uuids,
        )
    }

    private companion object {
        const val TAG = "BleScanner"

        /** Trailing zero padding is dropped: 31 bytes of "00" tells the reader nothing. */
        fun ByteArray.toHex(): String =
            dropLastWhile { it.toInt() == 0 }.joinToString("") { "%02X".format(it) }

        fun describeScanFailure(errorCode: Int): String = when (errorCode) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED ->
                "A scan is already running"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED ->
                "Bluetooth refused to register the scan; restarting Bluetooth usually clears it"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR ->
                "The Bluetooth stack reported an internal error"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED ->
                "This device does not support the requested scan"
            // Both are compile-time int constants, so referencing them below minSdk is safe:
            // the value is inlined and no field lookup happens at runtime.
            ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES ->
                "Too many scans are registered on this device"
            ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY ->
                "Scanning too often — Android throttles more than five scans in 30 seconds"
            else -> "Scan failed with error $errorCode"
        }
    }
}
