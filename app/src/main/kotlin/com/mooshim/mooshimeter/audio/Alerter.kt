package com.mooshim.mooshimeter.audio

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Continuity alert: a tone, or a vibration if the user prefers.
 *
 * Ported from legacy-app common/Alerter.java:164-198.
 *
 * The watchdog is the interesting part and is kept deliberately. [alert] must be re-armed
 * continuously; if the sample stream stops — the meter pauses, the input changes, the link
 * drops — the alert times out on its own instead of buzzing forever. The Java's comment
 * explains it: "the user might switch modes while we are alerting, causing an infinite
 * beep/vibe."
 */
class Alerter(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val tone = ContinuityTone(scope)
    private val vibration = Vibration(context)

    private var watchdog: Job? = null

    /** When true, vibrate rather than beep. Mirrors the VIBRATION_ALERT preference. */
    @Volatile
    var vibrateInsteadOfBeep: Boolean = false

    /** Alerts, and keeps alerting for [TIMEOUT_MILLIS] unless called again. */
    fun alert() {
        if (vibrateInsteadOfBeep) {
            tone.stop()
            vibration.start()
        } else {
            vibration.stop()
            tone.start()
        }

        watchdog?.cancel()
        watchdog = scope.launch {
            delay(TIMEOUT_MILLIS)
            stop()
        }
    }

    fun stop() {
        watchdog?.cancel()
        watchdog = null
        tone.stop()
        vibration.stop()
    }

    fun release() {
        stop()
        tone.release()
    }

    private companion object {
        const val TIMEOUT_MILLIS = 1_000L
    }
}
