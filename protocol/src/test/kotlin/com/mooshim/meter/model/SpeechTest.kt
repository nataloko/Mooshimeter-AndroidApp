package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTest {

    @Test
    fun `unit suffixes expand into words`() {
        assertTrue(Speech.formatForSpeaking(" 1.50mV").contains(" milli "))
        assertTrue(Speech.formatForSpeaking(" 1.50mV").contains(" volts "))
        assertTrue(Speech.formatForSpeaking(" 2.00kΩ").contains(" kilo "))
        assertTrue(Speech.formatForSpeaking(" 2.00kΩ").contains(" ohms "))
        assertTrue(Speech.formatForSpeaking(" 1.00MW").contains(" mega "))
        assertTrue(Speech.formatForSpeaking(" 1.00MW").contains(" watts "))
        assertTrue(Speech.formatForSpeaking(" 3.00A").contains(" amps "))
        assertTrue(Speech.formatForSpeaking(" 20.0C").contains(" celsius "))
        assertTrue(Speech.formatForSpeaking(" 68.0F").contains(" fahrenheit "))
    }

    @Test
    fun `a minus sign becomes the word neg`() {
        assertTrue(Speech.formatForSpeaking("-1.50V").startsWith("neg "))
    }

    /**
     * Without the digit guard, the per-character substitution turns "OUT OF RANGE" into
     * "OUT OF R amps NGE". That was a real bug (commit ad9cfd1).
     */
    @Test
    fun `non-numeric strings pass through untouched`() {
        assertEquals("OUT OF RANGE", Speech.formatForSpeaking("OUT OF RANGE"))
        assertEquals("INVALID INPUTS", Speech.formatForSpeaking("INVALID INPUTS"))
        assertEquals("", Speech.formatForSpeaking(""))
        assertEquals("", Speech.formatForSpeaking(null))
    }

    @Test
    fun `threshold is the larger of 20 percent of value and 5 percent of range`() {
        // Large value, so the relative term dominates: 0.2 * 10 = 2.
        assertEquals(2f, Speech.threshold(MeterReading(10f, 4, 20f, "V")), 1e-6f)
        // Near zero, the range term takes over: 0.05 * 20 = 1.
        assertEquals(1f, Speech.threshold(MeterReading(0f, 4, 20f, "V")), 1e-6f)
        // Magnitude only.
        assertEquals(2f, Speech.threshold(MeterReading(-10f, 4, 20f, "V")), 1e-6f)
    }

    @Test
    fun `the first reading is always spoken`() {
        val throttle = SpeechThrottle()
        assertNotNull(throttle.onReading(MeterReading(1f, 4, 10f, "V"), nowMillis = 0, engineBusy = false))
    }

    @Test
    fun `a small change inside the cooldown stays quiet`() {
        val throttle = SpeechThrottle()
        throttle.onReading(MeterReading(5f, 4, 10f, "V"), nowMillis = 0, engineBusy = false)

        // 5.1 V is well under the 1 V threshold (0.2 * 5).
        assertNull(throttle.onReading(MeterReading(5.1f, 4, 10f, "V"), nowMillis = 1_000, engineBusy = false))
    }

    @Test
    fun `a large change speaks immediately regardless of cooldown`() {
        val throttle = SpeechThrottle()
        throttle.onReading(MeterReading(5f, 4, 10f, "V"), nowMillis = 0, engineBusy = false)
        assertNotNull(throttle.onReading(MeterReading(9f, 4, 10f, "V"), nowMillis = 100, engineBusy = false))
    }

    @Test
    fun `an unchanged reading is repeated once the cooldown expires`() {
        val throttle = SpeechThrottle()
        val reading = MeterReading(5f, 4, 10f, "V")
        throttle.onReading(reading, nowMillis = 0, engineBusy = false)

        assertNull(throttle.onReading(reading, nowMillis = 9_999, engineBusy = false))
        assertNotNull(throttle.onReading(reading, nowMillis = 10_000, engineBusy = false))
    }

    /**
     * Never interrupt the engine mid-phrase; that produced the stutter fixed in e0237e2.
     * Crucially it must not consume the cooldown either, or a busy engine would silence the
     * next several readings.
     */
    @Test
    fun `a busy engine suppresses without consuming the cooldown`() {
        val throttle = SpeechThrottle()
        assertNull(throttle.onReading(MeterReading(5f, 4, 10f, "V"), nowMillis = 0, engineBusy = true))
        assertNotNull(throttle.onReading(MeterReading(5f, 4, 10f, "V"), nowMillis = 1, engineBusy = false))
    }

    @Test
    fun `the spoken phrase is the formatted display string`() {
        val throttle = SpeechThrottle()
        val phrase = throttle.onReading(MeterReading(1.5f, 4, 10f, "V"), 0, false)
        assertTrue("got '$phrase'", phrase!!.contains(" volts "))
    }

    @Test
    fun `out of range is announced verbatim`() {
        val throttle = SpeechThrottle()
        val phrase = throttle.onReading(MeterReading(500f, 4, 10f, "V"), 0, false)
        assertEquals("OUT OF RANGE", phrase)
    }

    @Test
    fun `reset restores first-reading behaviour`() {
        val throttle = SpeechThrottle()
        val reading = MeterReading(5f, 4, 10f, "V")
        throttle.onReading(reading, nowMillis = 0, engineBusy = false)
        assertNull(throttle.onReading(reading, nowMillis = 100, engineBusy = false))

        throttle.reset()
        assertNotNull(throttle.onReading(reading, nowMillis = 100, engineBusy = false))
    }
}
