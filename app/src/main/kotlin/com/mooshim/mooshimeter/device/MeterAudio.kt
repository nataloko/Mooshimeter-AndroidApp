package com.mooshim.mooshimeter.device

import android.content.Context
import com.mooshim.meter.device.Channel
import com.mooshim.meter.device.Mooshimeter
import com.mooshim.meter.model.SpeechThrottle
import com.mooshim.mooshimeter.audio.Alerter
import com.mooshim.mooshimeter.audio.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Turns one meter's sample stream into sound: the continuity buzzer and the spoken readout.
 *
 * Scoped to the session rather than the screen. The Java drove both from `DeviceActivity`
 * (legacy-app DeviceActivity.java:589-593), which is why it had to avoid pausing the meter in
 * `onPause` when speech was on (:167-175) — the audio died with the Activity otherwise. Here the
 * audio outlives the screen by construction, and the foreground service keeps the process alive.
 */
class MeterAudio(
    context: Context,
    private val meter: Mooshimeter,
    private val scope: CoroutineScope,
) {
    private val alerter = Alerter(context, scope)
    private val speaker = Speaker(context)
    private val throttle = SpeechThrottle()

    private val _speechOn = MutableStateFlow<Map<Channel, Boolean>>(emptyMap())

    /** Which channel, if any, is being read aloud. */
    val speechOn: StateFlow<Map<Channel, Boolean>> = _speechOn.asStateFlow()

    /** True while any channel is speaking, which is what keeps the foreground service up. */
    val speechActive: Boolean get() = _speechOn.value.values.any { it }

    var vibrateInsteadOfBeep: Boolean
        get() = alerter.vibrateInsteadOfBeep
        set(value) { alerter.vibrateInsteadOfBeep = value }

    /**
     * Master mute, covering the continuity tone, the vibration and the spoken readout alike.
     *
     * Enforced here rather than at each producer so there is exactly one place that decides
     * whether this app makes a noise — the continuity tone now plays through the media stream
     * and so ignores the phone's ringer switch, which makes this the only reliable way to
     * silence it.
     */
    @Volatile
    var muted: Boolean = true
        set(value) {
            field = value
            // Do not wait for the next sample: muting has to take effect while the tone is
            // already sounding, which is the moment anyone reaches for it.
            if (value) {
                alerter.stop()
                speaker.stop()
            }
        }

    init {
        scope.launch {
            meter.samples.collect { (channel, reading) ->
                // Continuity is checked on every sample of either channel: the diode input can
                // be on CH1, CH2 or both.
                if (!muted && meter.shouldSoundContinuity()) alerter.alert() else alerter.stop()

                if (!muted && _speechOn.value[channel] == true) {
                    // "Busy" covers the engine still binding as well as still talking. Both mean
                    // the utterance would be dropped, and the throttle must not spend its
                    // cooldown on a reading nobody hears.
                    val busy = speaker.isSpeaking || !speaker.isReady
                    throttle.onReading(reading, System.currentTimeMillis(), busy)
                        ?.let { speaker.speak(it) }
                }
            }
        }
    }

    /**
     * Turns the spoken readout on for [channel], or off if it was already on.
     *
     * Mutually exclusive across channels — two readings spoken at once are unintelligible.
     * `DeviceActivity.java:434-444`.
     */
    fun toggleSpeech(channel: Channel) {
        val wasOn = _speechOn.value[channel] == true
        _speechOn.value = if (wasOn) {
            emptyMap()
        } else {
            speaker.prepare()
            mapOf(channel to true)
        }
        throttle.reset()
        if (wasOn) speaker.stop()
    }

    fun release() {
        alerter.release()
        speaker.release()
    }
}
