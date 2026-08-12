package com.mooshim.meter.model

import kotlin.math.abs
import kotlin.math.max

/**
 * Decides when to speak a reading aloud, and turns the display string into something a
 * text-to-speech engine pronounces correctly.
 *
 * Ported from legacy-app common/SpeaksOnLargeChange.java.
 */
object Speech {

    /** Speak on a 20% change in the value... */
    const val RELATIVE_THRESHOLD = 0.20f

    /** ...or a 5% change relative to the range, whichever is larger. */
    const val RANGE_THRESHOLD = 0.05f

    /** ...and in any case no less often than this. */
    const val COOLDOWN_MILLIS = 10_000L

    /**
     * Expands unit suffixes into words.
     *
     * Without this, "5.00mV" is read as "five point zero zero meters volts".
     *
     * Non-numeric strings such as "OUT OF RANGE" are passed through untouched — otherwise the
     * per-character substitution mangles them ("OUT OF RANGE" would gain "amps" from the A).
     * That guard was a real bug fix (commit ad9cfd1) and is covered by a test.
     */
    fun formatForSpeaking(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        if (!text.any { it.isDigit() }) return text

        return buildString {
            for (c in text) {
                when (c) {
                    '-' -> append("neg ")
                    'm' -> append(" milli ")
                    'k' -> append(" kilo ")
                    'M' -> append(" mega ")
                    'A' -> append(" amps ")
                    'V' -> append(" volts ")
                    'Ω' -> append(" ohms ")
                    'W' -> append(" watts ")
                    'F' -> append(" fahrenheit ")
                    'C' -> append(" celsius ")
                    else -> append(c)
                }
            }
        }
    }

    /** The change that must accumulate before a reading is worth repeating. */
    fun threshold(reading: MeterReading): Float =
        max(abs(RELATIVE_THRESHOLD * reading.value), abs(RANGE_THRESHOLD * reading.max))
}

/**
 * Stateful half of the speech decision: remembers the last spoken value and enforces the
 * cooldown.
 *
 * The clock is a parameter so this is testable without waiting ten seconds. The Java used a
 * CooldownTimer built on Util.postDelayed, whose cancel never worked (Util allocated a fresh
 * Handler per call), so repeated fires stacked up and could expire the cooldown early. A
 * deadline comparison has no such failure mode.
 */
class SpeechThrottle(
    private val cooldownMillis: Long = Speech.COOLDOWN_MILLIS,
) {
    private var lastSpokenValue = 0f
    private var cooldownUntil = Long.MIN_VALUE

    /**
     * Returns the phrase to speak, or null to stay quiet.
     *
     * [engineBusy] short-circuits everything, so the engine is never asked to interrupt
     * itself — that produced the stuttering fixed in commit e0237e2.
     */
    fun onReading(reading: MeterReading, nowMillis: Long, engineBusy: Boolean): String? {
        if (engineBusy) return null

        val cooldownExpired = nowMillis >= cooldownUntil
        val changed = abs(lastSpokenValue - reading.value) > Speech.threshold(reading)
        if (!cooldownExpired && !changed) return null

        lastSpokenValue = reading.value
        cooldownUntil = nowMillis + cooldownMillis
        return Speech.formatForSpeaking(reading.toString())
    }

    fun reset() {
        lastSpokenValue = 0f
        cooldownUntil = Long.MIN_VALUE
    }
}
