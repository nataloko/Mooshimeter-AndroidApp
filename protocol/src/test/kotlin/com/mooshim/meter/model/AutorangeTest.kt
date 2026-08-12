package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutorangeTest {

    /** A typical current-range ladder, in amps. */
    private val ranges = listOf(0.01f, 0.1f, 1.0f, 10.0f)

    @Test
    fun `a comfortable reading holds the current range`() {
        // On the 1 A range: bounds are 0.9 * 0.1 = 0.09 up to 1.1 * 1.0 = 1.1.
        assertNull(Autorange.decide(2, ranges, 0.5f))
        assertNull(Autorange.decide(2, ranges, 0.1f))
        assertNull(Autorange.decide(2, ranges, 1.0f))
    }

    @Test
    fun `overrunning the range steps up`() {
        assertEquals(3, Autorange.decide(2, ranges, 1.2f))
        assertEquals(1, Autorange.decide(0, ranges, 0.02f))
    }

    @Test
    fun `falling well below the range steps down`() {
        // Below 0.9 * the next range down.
        assertEquals(1, Autorange.decide(2, ranges, 0.05f))
        assertEquals(0, Autorange.decide(1, ranges, 0.005f))
    }

    /**
     * The two walls. Without these the index would wrap — the Java guarded them explicitly
     * before its modulo (MooshimeterDevice.java:609-616).
     */
    @Test
    fun `the top range does not expand past itself`() {
        assertNull(Autorange.decide(ranges.lastIndex, ranges, 1e6f))
    }

    @Test
    fun `the bottom range does not shrink past itself`() {
        assertNull(Autorange.decide(0, ranges, 0f))
        assertNull(Autorange.decide(0, ranges, 1e-9f))
    }

    /**
     * The bands overlap deliberately: coming down from range n lands at 0.9x range n-1, well
     * inside it, so a value hovering at a boundary cannot ping-pong.
     */
    @Test
    fun `the hysteresis bands overlap so ranges cannot oscillate`() {
        val index = 2
        val downTo = Autorange.decide(index, ranges, 0.05f)!!
        assertEquals(1, downTo)
        // Having stepped down, the same value must not immediately step back up.
        assertNull(Autorange.decide(downTo, ranges, 0.05f))

        val upTo = Autorange.decide(index, ranges, 1.5f)!!
        assertEquals(3, upTo)
        assertNull(Autorange.decide(upTo, ranges, 1.5f))
    }

    @Test
    fun `the stored zero offset is applied before deciding`() {
        // 1.05 A alone would sit inside the 1 A range, but with a +0.1 offset it overruns.
        assertNull(Autorange.decide(2, ranges, 1.05f))
        assertEquals(3, Autorange.decide(2, ranges, 1.05f, offset = 0.1f))
    }

    @Test
    fun `negative values are ranged on magnitude`() {
        assertEquals(3, Autorange.decide(2, ranges, -1.2f))
        assertEquals(1, Autorange.decide(2, ranges, -0.05f))
    }

    @Test
    fun `bounds match the 1_1x and 0_9x factors`() {
        assertEquals(1.1f, Autorange.upperBound(ranges, 2), 1e-6f)
        assertEquals(0.09f, Autorange.lowerBound(ranges, 2), 1e-6f)
        // At the bottom, the lower bound refers to the range itself, making it unreachable.
        assertEquals(0.009f, Autorange.lowerBound(ranges, 0), 1e-6f)
    }

    @Test
    fun `malformed inputs decide nothing rather than throwing`() {
        assertNull(Autorange.decide(0, emptyList(), 1f))
        assertNull(Autorange.decide(9, ranges, 1f))
        assertNull(Autorange.decide(-1, ranges, 1f))
    }

    /**
     * RMS needs a fast, deep capture; DC does not. Expressed as chooser *names* rather than
     * the Java's hardcoded indices, which would select the wrong setting if firmware ever
     * reordered the choices.
     */
    @Test
    fun `sampling targets follow whether RMS is active`() {
        assertEquals(Autorange.SamplingTargets("4000", "256"), Autorange.samplingTargets(true))
        assertEquals(Autorange.SamplingTargets("125", "64"), Autorange.samplingTargets(false))
    }
}
