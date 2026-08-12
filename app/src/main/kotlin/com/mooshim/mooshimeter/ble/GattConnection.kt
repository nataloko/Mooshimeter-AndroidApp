package com.mooshim.mooshimeter.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import com.mooshim.meter.protocol.TimedBytes
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** What the GATT callbacks report, other than notifications. */
private sealed interface GattEvent {
    data class ConnectionState(val status: Int, val newState: Int) : GattEvent
    data class ServicesDiscovered(val status: Int) : GattEvent
    data class CharacteristicWritten(val uuid: UUID, val status: Int) : GattEvent
    data class DescriptorWritten(val characteristic: UUID, val status: Int) : GattEvent
}

/**
 * One GATT link to one meter.
 *
 * The original parked a thread on a condition variable for every operation, behind two
 * *process-wide* static `ReentrantLock`s (`PeripheralWrapper.protectedCall`, legacy-app
 * PeripheralWrapper.java:87-130) — so an operation on one meter blocked every other meter, and
 * a missing callback blocked the app. Here each operation suspends on the event flow with the
 * original's own timeout, and the only lock is a per-connection [Mutex] the BLE stack requires
 * anyway: one outstanding ATT operation per link.
 *
 * The collector for each operation is started UNDISPATCHED, so it is subscribed *before* the
 * operation is issued. Without that a fast reply can land between the two and be missed — the
 * race the Java avoided by holding its condition lock across both steps.
 */
@SuppressLint("MissingPermission")
class GattConnection(
    private val context: Context,
    private val device: BluetoothDevice,
) {
    private val events = MutableSharedFlow<GattEvent>(
        // Control events are small and rare; ample headroom, and dropping the oldest is
        // harmless because every waiter has a timeout.
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Notifications go through an unbounded channel rather than the shared flow above. A
     * dropped packet is not a lost update here — it desynchronises multi-packet reassembly and
     * corrupts every value after it — so this path must never drop, and `trySend` on an
     * unbounded channel never fails.
     */
    private val notificationChannel = Channel<TimedBytes>(Channel.UNLIMITED)

    /** The meter's packet stream. Single-consumer: `MeterLink`'s pump is the only reader. */
    val notifications: Flow<TimedBytes> = notificationChannel.receiveAsFlow()

    private val _connected = MutableStateFlow(false)

    /** Goes false when the link drops, whether we asked for it or the meter went away. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val opMutex = Mutex()

    /**
     * Where Android 17 delivers GATT callbacks. Single-threaded, so callbacks stay ordered, and
     * every handler only does a non-blocking `tryEmit`/`trySend`.
     */
    private val callbackExecutor: ExecutorService by lazy { Executors.newSingleThreadExecutor() }

    @Volatile
    private var gatt: BluetoothGatt? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            _connected.value = newState == BluetoothProfile.STATE_CONNECTED
            events.tryEmit(GattEvent.ConnectionState(status, newState))
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            events.tryEmit(GattEvent.ServicesDiscovered(status))
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            events.tryEmit(GattEvent.CharacteristicWritten(characteristic.uuid, status))
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            // Keyed by characteristic, not descriptor: every CCCD shares one UUID.
            events.tryEmit(
                GattEvent.DescriptorWritten(descriptor.characteristic.uuid, status),
            )
        }

        /** API 33+. The stack calls this one, never the deprecated pair, from Tiramisu on. */
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            deliver(characteristic.uuid, value)
        }

        /** API 31 and 32 only. */
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            // Guarded so a stack that called both would not deliver twice. The explicit value
            // parameter above is also what removes the original's "BLE stack sometimes gives us
            // a null here" defence (PeripheralWrapper.java:171-173).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            deliver(characteristic.uuid, characteristic.value ?: return)
        }

        private fun deliver(uuid: UUID, value: ByteArray) {
            if (uuid != MeterGatt.METER_SEROUT) return
            notificationChannel.trySend(TimedBytes(System.nanoTime(), value.copyOf()))
        }
    }

    /**
     * Connects, discovers services and switches on notifications.
     *
     * Returns null on success, or a human-readable reason.
     *
     * Retried as a whole, because the original reflectively called the hidden
     * `BluetoothGatt.refresh()` before discovery and its comment says discovery fails without it
     * (PeripheralWrapper.java:545-561). That method has been on the non-SDK blocklist since API
     * 28 and cannot be called. The mitigation is to check that the expected service really
     * turned up and, if not, tear the link down completely and try again — a full close/reopen
     * is what actually clears a stale service cache on a modern stack.
     */
    suspend fun connect(): String? {
        var lastFailure: String? = null
        for (attempt in 1..CONNECT_ATTEMPTS) {
            val failure = attemptConnect(attempt)
            if (failure == null) return null
            lastFailure = failure
            Log.w(TAG, "Connect attempt $attempt/$CONNECT_ATTEMPTS failed: $failure")
            closeGatt()
            if (attempt < CONNECT_ATTEMPTS) delay(RETRY_DELAY_MILLIS)
        }
        return lastFailure
    }

    private suspend fun attemptConnect(attempt: Int): String? {
        // App-wide, and held only across connect + discover. The stack copes badly with two
        // link setups at once; ordinary reads and writes are per-connection and not affected.
        connectGate.withLock {
            val state = awaitEvent(CONNECT_TIMEOUT_MILLIS, { it is GattEvent.ConnectionState }) {
                gatt = openGatt()
                gatt != null
            } as GattEvent.ConnectionState?
                ?: return "Could not reach the meter (timed out after ${CONNECT_TIMEOUT_MILLIS / 1000}s)"

            if (state.status != BluetoothGatt.GATT_SUCCESS) {
                return "Connection failed: ${describeStatus(state.status)}"
            }
            if (state.newState != BluetoothProfile.STATE_CONNECTED) {
                return "The meter disconnected immediately"
            }

            val live = gatt ?: return "Connection was closed while setting up"

            val discovered = awaitEvent(
                DISCOVER_TIMEOUT_MILLIS,
                { it is GattEvent.ServicesDiscovered },
            ) {
                // discoverServices() returns false when the stack is momentarily busy; the
                // original retried up to 20 times at 10 ms (PeripheralWrapper.java:313-321).
                var started = false
                for (i in 0 until DISCOVER_RETRIES) {
                    if (live.discoverServices()) {
                        started = true
                        break
                    }
                    delay(DISCOVER_RETRY_MILLIS)
                }
                started
            } as GattEvent.ServicesDiscovered?
                ?: return "The meter never finished describing itself"

            if (discovered.status != BluetoothGatt.GATT_SUCCESS) {
                return "Service discovery failed: ${describeStatus(discovered.status)}"
            }

            val service = live.getService(MeterGatt.METER_SERVICE)
            if (service == null) {
                return if (live.getService(MeterGatt.OAD_SERVICE) != null) {
                    "This meter is in firmware-update mode. Power it off and on to return it " +
                        "to normal operation."
                } else {
                    // The refresh() case: a stale cache, or a meter that is not what it claimed.
                    "The meter did not offer its measurement service" +
                        if (attempt < CONNECT_ATTEMPTS) " — retrying" else ""
                }
            }
            if (service.getCharacteristic(MeterGatt.METER_SERIN) == null ||
                service.getCharacteristic(MeterGatt.METER_SEROUT) == null
            ) {
                return "The meter's measurement service is missing its data characteristics"
            }
        }

        return when {
            enableNotifications(MeterGatt.METER_SEROUT) -> null
            else -> "Could not subscribe to the meter's data stream"
        }
    }

    /**
     * Opens the link.
     *
     * Android 17 replaced the `connectGatt` overloads with a settings object, and it is worth
     * taking: [BluetoothGattConnectionSettings.Builder.setAutomaticMtuEnabled] switches off the
     * MTU exchange the stack would otherwise do on its own. This protocol is hard-framed at 20
     * bytes — `[seq][payload <= 19]` — so a larger MTU buys nothing and only adds a round trip
     * with a decade-old TI radio at the far end. The older overload has no way to decline it.
     *
     * Callbacks are also delivered on an executor of our choosing rather than a binder thread.
     */
    private fun openGatt(): BluetoothGatt? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            val settings = BluetoothGattConnectionSettings.Builder()
                .setAutoConnectEnabled(false)
                .setAutomaticMtuEnabled(false)
                .setTransport(BluetoothDevice.TRANSPORT_LE)
                .build()
            device.connectGatt(settings, callbackExecutor, callback)
        } else {
            @Suppress("DEPRECATION")
            device.connectGatt(
                context.applicationContext,
                /* autoConnect = */ false,
                callback,
                BluetoothDevice.TRANSPORT_LE,
            )
        }

    /** Sends one packet. False if the write did not complete; the caller's timeout covers it. */
    suspend fun write(uuid: UUID, value: ByteArray): Boolean = opMutex.withLock {
        val live = gatt ?: return false
        val characteristic = characteristic(live, uuid) ?: return false

        val event = awaitEvent(
            WRITE_TIMEOUT_MILLIS,
            { it is GattEvent.CharacteristicWritten && it.uuid == uuid },
        ) {
            issueWrite(live, characteristic, value)
        } as GattEvent.CharacteristicWritten?

        event?.status == BluetoothGatt.GATT_SUCCESS
    }

    private suspend fun enableNotifications(uuid: UUID): Boolean = opMutex.withLock {
        val live = gatt ?: return false
        val characteristic = characteristic(live, uuid) ?: return false
        if (!live.setCharacteristicNotification(characteristic, true)) return false

        val cccd = characteristic.getDescriptor(MeterGatt.CLIENT_CHARACTERISTIC_CONFIG)
            ?: return false

        val event = awaitEvent(
            DESCRIPTOR_TIMEOUT_MILLIS,
            { it is GattEvent.DescriptorWritten && it.characteristic == uuid },
        ) {
            issueDescriptorWrite(live, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } as GattEvent.DescriptorWritten?

        event?.status == BluetoothGatt.GATT_SUCCESS
    }

    fun close() {
        closeGatt()
        notificationChannel.close()
        callbackExecutor.shutdown()
    }

    private fun closeGatt() {
        val live = gatt
        gatt = null
        _connected.value = false
        runCatching { live?.disconnect() }
        runCatching { live?.close() }
    }

    private fun characteristic(live: BluetoothGatt, uuid: UUID): BluetoothGattCharacteristic? =
        live.getService(MeterGatt.METER_SERVICE)?.getCharacteristic(uuid).also {
            if (it == null) Log.e(TAG, "No characteristic $uuid on this meter")
        }

    /**
     * Subscribes, then issues, then waits — in that order.
     *
     * [issue] returns false if the operation could not even be started, in which case there is
     * nothing to wait for.
     */
    private suspend fun awaitEvent(
        timeoutMillis: Long,
        matches: (GattEvent) -> Boolean,
        issue: suspend () -> Boolean,
    ): GattEvent? = coroutineScope {
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(timeoutMillis) { events.first(matches) }
        }
        if (!issue()) {
            waiter.cancel()
            return@coroutineScope null
        }
        waiter.await()
    }

    private fun issueWrite(
        live: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        // The meter's own write type, as the original used (it called writeCharacteristic
        // without ever setting one, PeripheralWrapper.java:436).
        live.writeCharacteristic(characteristic, value, characteristic.writeType) ==
            BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        run {
            characteristic.value = value
            live.writeCharacteristic(characteristic)
        }
    }

    private fun issueDescriptorWrite(
        live: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        live.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        run {
            descriptor.value = value
            live.writeDescriptor(descriptor)
        }
    }

    private companion object {
        const val TAG = "GattConnection"

        /** Timeouts as the original had them, PeripheralWrapper.java:282, :313-321, :437, :483. */
        const val CONNECT_TIMEOUT_MILLIS = 10_000L
        const val DISCOVER_TIMEOUT_MILLIS = 10_000L
        const val WRITE_TIMEOUT_MILLIS = 1_000L
        const val DESCRIPTOR_TIMEOUT_MILLIS = 3_000L
        const val DISCOVER_RETRIES = 20
        const val DISCOVER_RETRY_MILLIS = 10L

        const val CONNECT_ATTEMPTS = 3
        const val RETRY_DELAY_MILLIS = 500L

        /**
         * Held across connect + discover for the whole app. The original serialised *every* BLE
         * operation process-wide (`PeripheralWrapper.bleLock`); only link setup actually needs
         * it.
         */
        val connectGate = Mutex()

        fun describeStatus(status: Int): String = when (status) {
            BluetoothGatt.GATT_SUCCESS -> "success"
            8 -> "the link timed out (meter out of range, or switched off)"
            19 -> "the meter closed the connection"
            22 -> "the local stack closed the connection"
            133 -> "GATT_ERROR 133 — usually a stale connection; try again"
            else -> "status $status"
        }
    }
}
