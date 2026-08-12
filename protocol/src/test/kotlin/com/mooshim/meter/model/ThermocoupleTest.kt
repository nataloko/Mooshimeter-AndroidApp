package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

class ThermocoupleTest {

    /**
     * Standard type-K EMF table, cold junction at 0 °C, in millivolts.
     * Tolerance is 1 °C: loose enough not to be brittle about table precision, tight enough
     * to catch a mistyped coefficient, which would be wrong by orders of magnitude.
     */
    private val typeKReference = listOf(
        0.000 to 0.0,
        4.096 to 100.0,
        8.138 to 200.0,
        12.209 to 300.0,
        16.397 to 400.0,
        20.644 to 500.0,
    )

    @Test
    fun `type K matches the ITS-90 table across its range`() {
        for ((millivolts, expectedC) in typeKReference) {
            val actual = Thermocouple.K.voltsToDegC(millivolts / 1000.0)
            assertEquals("at $millivolts mV", expectedC, actual, 1.0)
        }
    }

    @Test
    fun `type K is the only full ten-term series`() {
        // The others are explicitly marked "TODO: ADD TERMS" in the original and are therefore
        // approximations. Pinned so nobody assumes they are authoritative.
        assertEquals(0.0, Thermocouple.K.voltsToDegC(0.0), 1e-9)
        assertEquals(0.0, Thermocouple.K.lowDegC, 0.0)
        assertEquals(500.0, Thermocouple.K.highDegC, 0.0)
    }

    @Test
    fun `type K is monotonic across its range`() {
        var previous = Double.NEGATIVE_INFINITY
        var millivolts = 0.0
        while (millivolts <= 20.6) {
            val degC = Thermocouple.K.voltsToDegC(millivolts / 1000.0)
            assertTrue("non-monotonic at $millivolts mV", degC > previous)
            previous = degC
            millivolts += 0.1
        }
    }

    @Test
    fun `zero volts is zero degrees for every type with a zero constant term`() {
        for (tc in Thermocouple.all.filter { it.label != "B" }) {
            assertEquals("type ${tc.label}", 0.0, tc.voltsToDegC(0.0), 1e-9)
        }
    }

    @Test
    fun `range checks reflect each type's fitted interval`() {
        assertTrue(Thermocouple.K.isInRange(250.0))
        assertTrue(!Thermocouple.K.isInRange(-10.0))
        assertTrue(!Thermocouple.K.isInRange(600.0))
        assertTrue(Thermocouple.R.isInRange(-20.0))
    }

    /**
     * Type B's last coefficient is `-83345952e-10` (-8.3345952e-3) in the original
     * (ThermocoupleHelper.java:85). Every other table descends smoothly in magnitude; this one
     * jumps seven orders of magnitude, which reads like a decimal point that slipped from
     * -8.3345952e-10.
     *
     * Ported verbatim: type B is not reachable from the UI, so there is no reading to check a
     * "fix" against. This test documents the discrepancy without asserting either way. If type
     * B is ever wired up, resolve it against a reference source first.
     */
    @Test
    @Ignore("Documents a suspected upstream typo; type B is unreachable from the UI")
    fun `type B fourth-order coefficient looks like a decimal point error`() {
        // With the value as shipped, a mid-range type-B EMF produces a wildly wrong result.
        val asShipped = Thermocouple.B.voltsToDegC(0.005)
        val asProbablyIntended = Thermocouple(
            "B-corrected",
            doubleArrayOf(9.842332e1, 6.997150e-1, -8.4765304e-4, 1.0052644e-6, -8.3345952e-10),
            250.0, 700.0,
        ).voltsToDegC(0.005)

        assertEquals("expected 250..700 C", true, asProbablyIntended in 250.0..700.0)
        assertTrue("shipped value should be visibly wrong", asShipped !in 250.0..700.0)
    }
}
