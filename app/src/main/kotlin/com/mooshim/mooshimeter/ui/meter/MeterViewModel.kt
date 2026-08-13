package com.mooshim.mooshimeter.ui.meter

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mooshim.meter.device.Channel
import com.mooshim.meter.device.MathMode
import com.mooshim.meter.device.MeterPreferences
import com.mooshim.meter.device.MeterState
import com.mooshim.meter.device.Mooshimeter
import com.mooshim.mooshimeter.device.MeterRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Resolves its session from the repository by address, so rotation and back-stack navigation
 * never disturb the connection.
 */
class MeterViewModel(
    private val address: String,
    private val repository: MeterRepository,
) : ViewModel() {

    private val session = repository.session(address)

    private val _disconnected = MutableStateFlow(session == null)
    val disconnected: StateFlow<Boolean> = _disconnected.asStateFlow()

    val state: StateFlow<MeterState> =
        session?.meter?.state ?: MutableStateFlow(MeterState()).asStateFlow()

    /** Which channel is being read aloud, if any. Owned by the session, so it survives the screen. */
    val speechOn: StateFlow<Map<Channel, Boolean>> =
        session?.audio?.speechOn ?: MutableStateFlow(emptyMap<Channel, Boolean>()).asStateFlow()

    init {
        // Start streaming as soon as the screen appears; the old app did the same on resume.
        session?.let { s -> viewModelScope.launch { s.meter.setStreaming(true) } }
    }

    fun setInput(channel: Channel, index: Int) = withMeter { it.setInput(channel, index) }
    fun setRange(channel: Channel, index: Int) = withMeter { it.setRange(channel, index) }
    fun setSampleRate(index: Int) = withMeter { it.setSampleRate(index) }
    fun setBufferDepth(index: Int) = withMeter { it.setBufferDepth(index) }
    fun toggleZero(channel: Channel) = withMeter { it.toggleZero(channel) }
    fun setLogging(on: Boolean) = withMeter { it.setLogging(on) }

    fun setMathMode(mode: MathMode) {
        session?.meter?.setMathMode(mode)
    }

    /** The app-wide mute, which starts on. Global rather than per-meter: it is about the phone. */
    val muted: StateFlow<Boolean> = repository.globalPreferences.state
        .map { it.muted }
        .stateIn(viewModelScope, SharingStarted.Eagerly, repository.globalPreferences.state.value.muted)

    fun toggleMute() = repository.globalPreferences.setMuted(!muted.value)

    fun toggleSpeech(channel: Channel) {
        val audio = session?.audio ?: return
        val turningOn = audio.speechOn.value[channel] != true
        audio.toggleSpeech(channel)
        // Asking for a readout while muted is not ambiguous, so honour it rather than leaving a
        // button that lights up and says nothing. The mute control flips in the bar, so the
        // change is visible rather than silent.
        if (turningOn && muted.value) repository.globalPreferences.setMuted(false)
    }

    /** Per-meter settings; the auto-range flags drive both the menus and the autorange loop. */
    val preferences: StateFlow<MeterPreferences> = repository.meterPreferences.state(address)

    fun setAutoRange(channel: Channel, auto: Boolean) =
        repository.meterPreferences.setAutoRange(address, channel, auto)

    fun setAutoRate(auto: Boolean) = repository.meterPreferences.setAutoRate(address, auto)

    fun setAutoDepth(auto: Boolean) = repository.meterPreferences.setAutoDepth(address, auto)

    fun loggingStatusMessage(status: Int): String =
        session?.meter?.loggingStatusMessage(status) ?: ""

    // ---- Reboot and shipping mode ----

    /** False on firmware without a REBOOT node, where the menu simply does not offer them. */
    val canReboot: Boolean get() = session?.meter?.canReboot == true

    /**
     * Why the meter went away, when the app is the one that sent it away. Null for an ordinary
     * drop, where "Meter disconnected" is the whole story — but after a deliberate reboot or
     * hibernation the difference between "it broke" and "it did what you asked" is the whole
     * message, and shipping mode in particular is unrecoverable without knowing how to wake it.
     */
    private val _disconnectNotice = MutableStateFlow<String?>(null)
    val disconnectNotice: StateFlow<String?> = _disconnectNotice.asStateFlow()

    fun reboot() = powerCommand(REBOOTING) { it.reboot() }

    fun enterShippingMode() = powerCommand(HIBERNATING) { it.enterShippingMode() }

    /**
     * Sends the command and then tears the session down deliberately, rather than waiting to
     * notice the link has died. The meter is gone the instant it reads the byte; leaving GATT
     * open would only mean the stack holds a connection to nothing until it times out.
     */
    private fun powerCommand(notice: String, send: suspend (Mooshimeter) -> Boolean) {
        val meter = session?.meter ?: return
        viewModelScope.launch {
            if (!send(meter)) return@launch
            _disconnectNotice.value = notice
            disconnect()
        }
    }

    fun disconnect() {
        repository.disconnect(address)
        _disconnected.value = true
    }

    private companion object {
        const val REBOOTING =
            "Meter rebooting. It should reappear in the scan list within a few seconds."

        const val HIBERNATING = "Meter in shipping mode. Its radio is off, so it will not " +
            "appear in the scan list at all — bridge the C and Ω inputs for ten seconds to " +
            "wake it."
    }

    private fun withMeter(block: suspend (Mooshimeter) -> Unit) {
        val meter = session?.meter ?: return
        viewModelScope.launch { block(meter) }
    }
}
