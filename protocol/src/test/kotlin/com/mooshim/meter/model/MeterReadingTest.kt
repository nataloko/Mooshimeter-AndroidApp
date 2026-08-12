package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeterReadingTest {

    /**
     * Load-bearing, not a degenerate case: a zero max makes toString return the bare units,
     * which is how the meter screen shows "INVALID INPUTS" for an unusable math channel
     * (MooshimeterDevice.java:810). Deleting this "simplification" breaks that display.
     */
    @Test
    fun `a zero max renders the units alone`() {
        assertEquals("INVALID INPUTS", MeterReading(0f, 0, 0f, "INVALID INPUTS").toString())
        assertEquals("", MeterReading(0f).toString())
        // Even a non-zero value is suppressed.
        assertEquals("PENDING", MeterReading(123f, 4, 0f, "PENDING").toString())
    }

    @Test
    fun `non-negative values carry a leading space so the sign column does not jitter`() {
        val positive = MeterReading(1.0f, 4, 10f, "V").toString()
        val negative = MeterReading(-1.0f, 4, 10f, "V").toString()

        assertTrue("expected a leading space, got '$positive'", positive.startsWith(" "))
        assertTrue("expected a leading minus, got '$negative'", negative.startsWith("-"))
        assertEquals("both must occupy the same width", positive.length, negative.length)

        assertTrue(MeterReading(0f, 4, 10f, "V").toString().startsWith(" "))
    }

    /**
     * The threshold is 1.2x the max handed in — and the max handed in is already 1.1x the
     * nominal range (Autorange.UPPER_FACTOR), so what a user sees is 1.32x nominal.
     */
    @Test
    fun `out of range trips just above 1_2x the max`() {
        val max = 10f
        assertFalse(MeterReading(11.9f, 4, max, "V").isOutOfRange)
        assertFalse(MeterReading(12.0f, 4, max, "V").isOutOfRange)
        assertTrue(MeterReading(12.1f, 4, max, "V").isOutOfRange)
        assertTrue(MeterReading(-12.1f, 4, max, "V").isOutOfRange)

        assertEquals("OUT OF RANGE", MeterReading(50f, 4, max, "V").toString())
        assertEquals("OUT OF RANGE", MeterReading(-50f, 4, max, "V").toString())
    }

    @Test
    fun `SI prefix follows the range, not the value`() {
        // A small value on a large range still reads in the range's units.
        fun render(value: Float, max: Float) = MeterReading(value, 6, max, "V").toString().trim()

        assertTrue("volts range", render(1.5f, 10f).endsWith("V") && !render(1.5f, 10f).contains("m"))
        assertTrue("millivolt range", render(0.0015f, 0.01f).endsWith("mV"))
        assertTrue("kilo range", render(1500f, 10000f).endsWith("kV"))
    }

    @Test
    fun `prefix selection is stable across decade boundaries`() {
        // Walk the decades and assert we always land on a prefix from the table, never crash.
        val prefixes = listOf("n", "μ", "m", "", "k", "M", "G")
        var max = 1e-9f
        while (max < 1e9f) {
            val rendered = MeterReading(max / 2f, 4, max, "V").toString()
            assertTrue(
                "'$rendered' for max=$max should end in a known prefix + V",
                prefixes.any { rendered.endsWith("${it}V") },
            )
            max *= 10f
        }
    }

    @Test
    fun `an absurd range clamps instead of throwing`() {
        // The Java would have indexed past the 7-element prefix table here.
        val rendered = MeterReading(1f, 4, 1e30f, "V").toString()
        assertTrue(rendered.endsWith("GV"))
    }

    @Test
    fun `digit count derives from effective number of bits`() {
        // floor(enob * log10 2)
        assertEquals(0, MeterReading.digitsForEnob(3f))
        assertEquals(3, MeterReading.digitsForEnob(12f))
        assertEquals(6, MeterReading.digitsForEnob(20f))
    }

    @Test
    fun `more digits means more decimal places`() {
        val coarse = MeterReading(1.23456f, 3, 10f, "V").toString()
        val fine = MeterReading(1.23456f, 6, 10f, "V").toString()
        assertTrue("'$fine' should be longer than '$coarse'", fine.length > coarse.length)
    }

    /**
     * Apparent power: volts times amps. Units concatenate, sort, and the "AV" that falls out
     * is special-cased to watts.
     */
    @Test
    fun `multiply sorts units and folds amp-volt into watts`() {
        val volts = MeterReading(10f, 6, 20f, "V")
        val amps = MeterReading(2f, 4, 5f, "A")

        val product = MeterReading.multiply(volts, amps)
        assertEquals(20f, product.value, 1e-6f)
        assertEquals(100f, product.max, 1e-6f)
        assertEquals("W", product.units)
        assertEquals("digits average", 5, product.digits)

        // Order does not matter, because the units are sorted before the lookup.
        assertEquals("W", MeterReading.multiply(amps, volts).units)
    }

    @Test
    fun `multiply leaves other unit pairs concatenated and sorted`() {
        val a = MeterReading(2f, 4, 10f, "V")
        val b = MeterReading(3f, 4, 10f, "V")
        assertEquals("VV", MeterReading.multiply(a, b).units)
    }

    @Test
    fun `equality covers every field the display depends on`() {
        assertEquals(MeterReading(1f, 4, 10f, "V"), MeterReading(1f, 4, 10f, "V"))
        assertTrue(MeterReading(1f, 4, 10f, "V") != MeterReading(1f, 4, 10f, "A"))
        assertTrue(MeterReading(1f, 4, 10f, "V") != MeterReading(1f, 5, 10f, "V"))
    }
}
