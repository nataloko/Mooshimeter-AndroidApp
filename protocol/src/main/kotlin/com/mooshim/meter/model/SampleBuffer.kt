package com.mooshim.meter.model

import com.mooshim.meter.protocol.MeterLog
import com.mooshim.meter.protocol.ValueCodec
import java.nio.ByteBuffer

/**
 * Decodes raw sample buffers streamed from the meter in buffer mode.
 *
 * Ported from `MooshimeterDevice.interpretSampleBuffer` and
 * `MooshimeterDeviceBase.getInt24` (legacy-app MooshimeterDevice.java:198-214,
 * MooshimeterDeviceBase.java:113-123).
 */
object SampleBuffer {

    /** The ADC is 24-bit, so this is the only width seen in practice. */
    const val EXPECTED_BITS_PER_SAMPLE = 24

    /**
     * Reads a 24-bit little-endian sample and sign-extends it to 32 bits, advancing [buf].
     */
    fun getInt24(buf: ByteBuffer): Int {
        val low = buf.get().toInt() and 0xFF
        val mid = buf.get().toInt() and 0xFF
        val high = buf.get().toInt() // signed on purpose: bit 23 is the sign
        return (high shl 16) or (mid shl 8) or low
    }

    /**
     * Decodes a buffer of packed samples into native units.
     *
     * @param bitsPerSample the meter's CHx:BUF_BPS
     * @param lsbToNative the meter's CHx:BUF_LSB2NATIVE scale factor
     *
     * The Java wrapped this payload with `ByteBuffer.wrap` and never set little-endian
     * (MooshimeterDevice.java:199), unlike its own shared `wrap()` helper — so the 16-bit
     * branch decoded big-endian while the 24-bit branch decoded little-endian. That is
     * dormant because the hardware always reports 24, but it would silently corrupt the graph
     * on any meter that did not. Everything here is little-endian, and an unexpected width
     * is logged.
     */
    fun decode(payload: ByteArray, bitsPerSample: Int, lsbToNative: Float): FloatArray {
        val bytesPerSample = bitsPerSample / 8
        require(bytesPerSample in 1..3) {
            "Unsupported sample width: $bitsPerSample bits"
        }
        if (bitsPerSample != EXPECTED_BITS_PER_SAMPLE) {
            MeterLog.current.w(
                TAG,
                "Meter reports $bitsPerSample bits per sample, not $EXPECTED_BITS_PER_SAMPLE; " +
                    "decoding little-endian (the Java read this width big-endian)",
            )
        }

        val buf = ValueCodec.buffer(payload)
        val count = payload.size / bytesPerSample
        val out = FloatArray(count)
        for (i in 0 until count) {
            val raw = when (bytesPerSample) {
                3 -> getInt24(buf)
                2 -> buf.getShort().toInt()
                else -> buf.get().toInt()
            }
            out[i] = raw * lsbToNative
        }
        return out
    }

    private const val TAG = "SampleBuffer"
}
