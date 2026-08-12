package com.mooshim.mooshimeter.device

import android.content.Context
import com.mooshim.meter.device.Mooshimeter
import com.mooshim.mooshimeter.prefs.GlobalPreferences
import com.mooshim.mooshimeter.prefs.MeterPreferencesStore
import com.mooshim.mooshimeter.service.MeterConnectionService
import com.mooshim.meter.protocol.InMemoryTreeCache
import com.mooshim.meter.protocol.MeterLink
import com.mooshim.meter.protocol.TreeAttachResult
import com.mooshim.meter.protocol.TreeCache
import com.mooshim.meter.sim.FakeMeterTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A meter the user can see, whether discovered over BLE or simulated. */
data class DiscoveredMeter(
    val address: String,
    val name: String,
    val rssi: Int?,
    val buildTime: Int?,
    val simulated: Boolean = false,
    /** False only for the diagnostic scan, which reports every BLE device in range. */
    val isMeter: Boolean = true,
    /** The meter is sitting in its bootloader and has no measurement service to connect to. */
    val oadMode: Boolean = false,
) {
    /**
     * Firmware older than Feb 2016 speaks an entirely different protocol — one GATT
     * characteristic per packed C struct — which this rewrite deliberately does not support.
     * `BLEDeviceBase.chooseSubclass` (legacy-app BLEDeviceBase.java:89-109).
     */
    val supported: Boolean
        get() = simulated ||
            (isMeter && !oadMode && (buildTime ?: 0) >= LEGACY_FIRMWARE_CUTOFF)

    companion object {
        const val LEGACY_FIRMWARE_CUTOFF = 1454355414
    }
}

/** A live connection to one meter, with the audio it drives. */
class MeterSession(
    val address: String,
    val meter: Mooshimeter,
    val audio: MeterAudio,
    val simulated: Boolean,
    private val scope: CoroutineScope,
) {
    fun close() {
        audio.release()
        meter.link.stop()
        scope.cancel()
    }
}

/**
 * Owns every live meter connection, for the process.
 *
 * The Java kept this in a `static Map` on an Activity subclass (legacy-app MyActivity.java:20),
 * which is why DeviceActivity carried the comment "I still don't understand why, but mMeter
 * keeps getting set to null! WHY ANDROID WHY?!" — process death took the static with it. Here
 * the repository is owned by the Application and ViewModels look sessions up by address, so
 * rotation is a non-event and process death surfaces honestly as "disconnected".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeterRepository(
    private val context: Context,
    private val treeCache: TreeCache = InMemoryTreeCache(),
    val globalPreferences: GlobalPreferences,
    val meterPreferences: MeterPreferencesStore,
) {
    private val _sessions = MutableStateFlow<Map<String, MeterSession>>(emptyMap())
    val sessions: StateFlow<Map<String, MeterSession>> = _sessions.asStateFlow()

    private val connectLock = Mutex()

    fun session(address: String): MeterSession? = _sessions.value[address]

    /**
     * Connects to a meter and performs the tree handshake.
     *
     * Each session gets a single-threaded dispatcher, which is what makes ConfigTree mutation
     * safe by construction — it replaces the Java's `Dispatcher("bg_thread")` single-thread
     * executor without blocking anything.
     */
    suspend fun connect(discovered: DiscoveredMeter): ConnectResult = connectLock.withLock {
        session(discovered.address)?.let { return ConnectResult.Success(it) }

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default.limitedParallelism(1),
        )

        val transport = when {
            discovered.simulated -> FakeMeterTransport(scope)
            else -> return ConnectResult.Failed(
                "Real Bluetooth connections are not wired up yet; that is milestone M3 and " +
                    "needs a meter to verify against.",
            )
        }

        val link = MeterLink(transport, scope, cache = treeCache)
        link.start()

        // Read synchronously off a StateFlow: autoranging consults this on every sample, so it
        // must not suspend on a DataStore read there.
        val prefs = meterPreferences.state(discovered.address)
        val meter = Mooshimeter(link, scope) { prefs.value }
        return when (val attach = meter.initialize()) {
            is TreeAttachResult.Failed -> {
                link.stop()
                ConnectResult.Failed(attach.reason)
            }

            is TreeAttachResult.Success -> {
                val audio = MeterAudio(context, meter, scope)
                // Keep the alerter following the preference for as long as the session lives.
                scope.launch {
                    globalPreferences.state.collect { audio.vibrateInsteadOfBeep = it.vibrationAlert }
                }
                val session =
                    MeterSession(discovered.address, meter, audio, discovered.simulated, scope)
                _sessions.value = _sessions.value + (discovered.address to session)
                // Only for a real meter. The connectedDevice service type requires a granted
                // Bluetooth permission, and the simulator legitimately has none — starting it
                // there is a SecurityException that kills the app.
                if (!discovered.simulated) MeterConnectionService.start(context)
                ConnectResult.Success(session)
            }
        }
    }

    fun disconnect(address: String) {
        _sessions.value[address]?.close()
        _sessions.value = _sessions.value - address
    }

    fun disconnectAll() {
        _sessions.value.values.forEach { it.close() }
        _sessions.value = emptyMap()
    }

    companion object {
        /** The simulator's stand-in advertisement. */
        val SIMULATED = DiscoveredMeter(
            address = "00:00:00:00:00:01",
            name = "Simulated Mooshimeter",
            rssi = null,
            buildTime = 1700000000,
            simulated = true,
        )
    }
}

sealed interface ConnectResult {
    data class Success(val session: MeterSession) : ConnectResult
    data class Failed(val reason: String) : ConnectResult
}
