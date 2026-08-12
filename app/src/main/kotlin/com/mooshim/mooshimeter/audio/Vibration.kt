package com.mooshim.mooshimeter.audio

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * The vibrate-instead-of-beep alternative for the continuity buzzer.
 *
 * Ported from legacy-app common/Alerter.java:34,:152-162. Same pattern; the API is the
 * minSdk-31 one, so `VibratorManager` rather than the deprecated `getSystemService(VIBRATOR)`.
 */
class Vibration(context: Context) {

    private val vibrator: Vibrator? =
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
            ?.defaultVibrator

    private var running = false

    /** Repeats until [stop]. Safe to call on every sample. */
    fun start() {
        val vibrator = vibrator ?: return
        if (running) return
        running = true
        // { wait 0, on 50, wait 200, on 50 }, repeating from index 2 — a double pulse then a
        // steady pulse train, exactly as the Java had it.
        vibrator.vibrate(VibrationEffect.createWaveform(PATTERN, REPEAT_FROM))
    }

    fun stop() {
        if (!running) return
        running = false
        vibrator?.cancel()
    }

    private companion object {
        val PATTERN = longArrayOf(0, 50, 200, 50)
        const val REPEAT_FROM = 2
    }
}
