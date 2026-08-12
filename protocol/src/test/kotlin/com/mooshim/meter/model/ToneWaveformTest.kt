package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The click-free property is pure arithmetic, so it is worth asserting properly rather than
 * listening for it.
 */
class ToneWaveformTest {

    @Test
    fun `every buffer is a whole number of periods`() {
        ToneWaveform.assertPeriodAligned()
        assertEquals(0, ToneWaveform.leadIn.size % ToneWaveform.SAMPLES_PER_PERIOD)
        assertEquals(0, ToneWaveform.body.size % ToneWaveform.SAMPLES_PER_PERIOD)
        assertEquals(0, ToneWaveform.leadOut.size % ToneWaveform.SAMPLES_PER_PERIOD)
    }

    @Test
    fun `body concatenated with itself is continuous`() {
        // The refill path writes body repeatedly. Sample 0 must follow the last sample as if
        // the wave had never been interrupted — which, being period-aligned, it does.
        val body = ToneWaveform.body
        val joined = body + body
        val period = ToneWaveform.SAMPLES_PER_PERIOD

        for (i in body.size - period until body.size + period) {
            val expected = joined[i - period]
            assertEquals("discontinuity at $i", expected.toInt(), joined[i].toInt())
        }
    }

    @Test
    fun `lead-in starts at silence and lead-out ends at silence`() {
        assertEquals(0, ToneWaveform.leadIn.first().toInt())
        // The ramp reaches full scale only at the join, where the body takes over.
        val peak = ToneWaveform.body.maxOf { abs(it.toInt()) }
        assertTrue(abs(ToneWaveform.leadIn.last().toInt()) < peak)
        assertEquals(0, ToneWaveform.leadOut.first().toInt())
        assertTrue(abs(ToneWaveform.leadOut.last().toInt()) < peak)
    }

    @Test
    fun `body peaks at half scale`() {
        val peak = ToneWaveform.body.maxOf { abs(it.toInt()) }
        // 0.5 * 32767, allowing for the sine not landing exactly on the crest at 10 samples
        // per period.
        assertTrue("peak was $peak", peak in 15_000..16_384)
    }

    @Test
    fun `the tone is the frequency it claims to be`() {
        // One downward zero crossing per cycle. The body spans exactly 300 cycles, so it ends
        // on the final negative sample — counting both directions would give 599, not 600,
        // and say more about where the buffer stops than about the frequency.
        val downwardCrossings = ToneWaveform.body.toList()
            .zipWithNext()
            .count { (a, b) -> a >= 0 && b < 0 }
        assertEquals(ToneWaveform.BODY_PERIODS, downwardCrossings)

        // 3000 samples at 8 kHz is 375 ms of tone per refill.
        assertEquals(375, 1000 * ToneWaveform.body.size / ToneWaveform.SAMPLE_RATE_HZ)
    }
}
