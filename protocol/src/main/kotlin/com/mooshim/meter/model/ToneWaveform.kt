package com.mooshim.meter.model

import kotlin.math.PI
import kotlin.math.sin

/**
 * PCM for the continuity buzzer: a lead-in, a repeatable body, and a lead-out.
 *
 * Ported from legacy-app common/Alerter.java:18-68. The arithmetic lives here, away from
 * Android, because the property that matters is arithmetic: **every buffer is a whole number of
 * wave periods**. Each buffer restarts the sine at phase zero, so if any of them held a partial
 * period the joins would step discontinuously and you would hear a click at the start of the
 * tone, at every refill, and at the end. Commit a9ace48 in the old app was exactly that fix.
 *
 * [samplesPerPeriod] is integral only because 8000 Hz divides evenly by 800 Hz. Change either
 * constant and the check in [assertPeriodAligned] fails rather than quietly producing a tone
 * that clicks.
 */
object ToneWaveform {

    const val SAMPLE_RATE_HZ = 8000
    const val TONE_HZ = 800

    /** 10 samples at 8 kHz / 800 Hz. */
    const val SAMPLES_PER_PERIOD = SAMPLE_RATE_HZ / TONE_HZ

    const val LEAD_IN_PERIODS = 10
    const val BODY_PERIODS = 300
    const val LEAD_OUT_PERIODS = 10

    /** Half scale, as the Java had it — full scale clips on some speakers. */
    private const val AMPLITUDE = 0.5

    /** Ramped up from silence, so the tone starts without a click. */
    val leadIn: ShortArray by lazy {
        val n = LEAD_IN_PERIODS * SAMPLES_PER_PERIOD
        ShortArray(n) { i -> (sample(i) * (i.toFloat() / n)).toInt().toShort() }
    }

    /** Full volume, and safe to concatenate with itself indefinitely. */
    val body: ShortArray by lazy {
        val n = BODY_PERIODS * SAMPLES_PER_PERIOD
        ShortArray(n) { i -> sample(i).toInt().toShort() }
    }

    /** Ramped back down, so the tone ends without a click. */
    val leadOut: ShortArray by lazy {
        val n = LEAD_OUT_PERIODS * SAMPLES_PER_PERIOD
        ShortArray(n) { i -> (sample(i) * (1f - i.toFloat() / n)).toInt().toShort() }
    }

    private fun sample(i: Int): Float =
        (AMPLITUDE * sin(2.0 * PI * i / SAMPLES_PER_PERIOD) * Short.MAX_VALUE).toFloat()

    /**
     * Throws if the constants no longer produce period-aligned buffers.
     *
     * Called from the audio path at startup so a bad edit surfaces immediately rather than as a
     * faint tick somebody attributes to the speaker.
     */
    fun assertPeriodAligned() {
        require(SAMPLE_RATE_HZ % TONE_HZ == 0) {
            "Sample rate $SAMPLE_RATE_HZ is not a whole multiple of tone $TONE_HZ; " +
                "the tone buffers cannot be period-aligned and the tone will click."
        }
        for ((name, buffer) in listOf("leadIn" to leadIn, "body" to body, "leadOut" to leadOut)) {
            require(buffer.size % SAMPLES_PER_PERIOD == 0) {
                "$name is ${buffer.size} samples, not a multiple of $SAMPLES_PER_PERIOD"
            }
        }
    }
}
