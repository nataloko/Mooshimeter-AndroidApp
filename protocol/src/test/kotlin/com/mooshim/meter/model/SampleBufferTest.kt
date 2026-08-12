package com.mooshim.meter.model

import com.mooshim.meter.protocol.ValueCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SampleBufferTest {

    private fun int24(vararg bytes: Int): Int =
        SampleBuffer.getInt24(ValueCodec.buffer(bytes.map { it.toByte() }.toByteArray()))

    @Test
    fun `getInt24 sign-extends at the 24-bit boundary`() {
        assertEquals(0, int24(0x00, 0x00, 0x00))
        assertEquals(1, int24(0x01, 0x00, 0x00))
        assertEquals(-1, int24(0xFF, 0xFF, 0xFF))

        // Largest positive and most negative 24-bit values.
        assertEquals(8_388_607, int24(0xFF, 0xFF, 0x7F))
        assertEquals(-8_388_608, int24(0x00, 0x00, 0x80))

        // Just either side of the sign bit.
        assertEquals(8_388_606, int24(0xFE, 0xFF, 0x7F))
        assertEquals(-8_388_607, int24(0x01, 0x00, 0x80))
    }

    @Test
    fun `getInt24 reads little-endian and advances three bytes`() {
        val buf = ValueCodec.buffer(byteArrayOf(0x78, 0x56, 0x34, 0x11, 0x22, 0x33))
        assertEquals(0x345678, SampleBuffer.getInt24(buf))
        assertEquals(3, buf.position())
        assertEquals(0x332211, SampleBuffer.getInt24(buf))
    }

    @Test
    fun `24-bit buffers decode and scale to native units`() {
        // Two samples: +1 and -1 LSB, scaled by 0.5.
        val payload = byteArrayOf(0x01, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertArrayEquals(
            floatArrayOf(0.5f, -0.5f),
            SampleBuffer.decode(payload, bitsPerSample = 24, lsbToNative = 0.5f),
            1e-9f,
        )
    }

    /**
     * The Java wrapped this payload without setting little-endian, so the 16-bit branch read
     * big-endian while the 24-bit branch read little-endian (MooshimeterDevice.java:199 vs
     * MooshimeterDeviceBase.java:121). Dormant on real hardware, which is always 24-bit, but
     * every width is little-endian here.
     */
    @Test
    fun `narrower widths decode little-endian too`() {
        // Low byte first: [0x02, 0x01] is 0x0102 = 258. The Java read this width big-endian,
        // which would have given 0x0201 = 513.
        assertArrayEquals(
            floatArrayOf(258f),
            SampleBuffer.decode(byteArrayOf(0x02, 0x01), bitsPerSample = 16, lsbToNative = 1f),
            0f,
        )
        assertArrayEquals(
            floatArrayOf(-2f, 3f),
            SampleBuffer.decode(byteArrayOf(0xFE.toByte(), 0x03), bitsPerSample = 8, lsbToNative = 1f),
            0f,
        )
    }

    @Test
    fun `sample count follows the payload length`() {
        val payload = ByteArray(30)
        assertEquals(10, SampleBuffer.decode(payload, 24, 1f).size)
        assertEquals(15, SampleBuffer.decode(payload, 16, 1f).size)
        assertEquals(30, SampleBuffer.decode(payload, 8, 1f).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an impossible sample width is rejected`() {
        SampleBuffer.decode(ByteArray(8), bitsPerSample = 64, lsbToNative = 1f)
    }
}
