package com.mooshim.mooshimeter.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ScanRecordParserTest {

    private val meterService: UUID = UUID.fromString("1BC5FFA0-0200-62AB-E411-F254E005DBD4")

    /** The UUID as it appears on the wire: canonical bytes, reversed. */
    private fun wireBytes(uuid: UUID): ByteArray {
        val out = ByteArray(16)
        for (k in 0 until 8) out[15 - k] = (uuid.mostSignificantBits ushr (56 - 8 * k)).toByte()
        for (k in 0 until 8) out[7 - k] = (uuid.leastSignificantBits ushr (56 - 8 * k)).toByte()
        return out
    }

    private fun field(type: Int, payload: ByteArray): ByteArray =
        byteArrayOf((payload.size + 1).toByte(), type.toByte()) + payload

    private fun littleEndian(value: Int) = ByteArray(4) { (value ushr (8 * it)).toByte() }

    @Test
    fun `a service UUID is read back from wire order`() {
        val record = field(0x06, wireBytes(meterService))
        val parsed = ScanRecordParser.parse(record)
        assertEquals(listOf(meterService), parsed.serviceUuids)
    }

    @Test
    fun `the build time is a bare little-endian int in manufacturer data`() {
        // Feb 2016: the cutoff below which a meter is legacy firmware.
        val buildTime = 1454355414
        val record = field(0xFF, littleEndian(buildTime))
        assertEquals(buildTime, ScanRecordParser.parse(record).buildTime)
    }

    @Test
    fun `a real-shaped advertisement yields both fields`() {
        val record = field(0x01, byteArrayOf(0x06)) + // flags
            field(0x06, wireBytes(meterService)) +
            field(0xFF, littleEndian(1500000000)) +
            ByteArray(5) // zero padding, as the radio sends

        val parsed = ScanRecordParser.parse(record)
        assertEquals(listOf(meterService), parsed.serviceUuids)
        assertEquals(1500000000, parsed.buildTime)
    }

    /**
     * The original discarded this case: by the time it checked bounds, `i` pointed at the
     * payload and `field_length` was the payload length, so a payload ending exactly at the
     * last byte tripped `i + field_length >= scanRecord.length`.
     */
    @Test
    fun `a field ending exactly at the last byte is kept`() {
        val record = field(0xFF, littleEndian(1234567))
        assertEquals("no padding at all", 6, record.size)
        assertEquals(1234567, ScanRecordParser.parse(record).buildTime)
    }

    @Test
    fun `zero padding ends the walk`() {
        val record = field(0xFF, littleEndian(42)) + ByteArray(25)
        assertEquals(42, ScanRecordParser.parse(record).buildTime)
    }

    @Test
    fun `a truncated field is ignored rather than read out of bounds`() {
        // Claims 16 payload bytes but only 4 follow.
        val record = byteArrayOf(17, 0x06, 1, 2, 3, 4)
        val parsed = ScanRecordParser.parse(record)
        assertTrue(parsed.serviceUuids.isEmpty())
        assertNull(parsed.buildTime)
    }

    @Test
    fun `an empty or garbage record parses to nothing`() {
        assertEquals(ScanRecordParser.Advertisement(), ScanRecordParser.parse(ByteArray(0)))
        assertEquals(ScanRecordParser.Advertisement(), ScanRecordParser.parse(ByteArray(31)))
    }

    @Test
    fun `unknown AD types are skipped without losing later fields`() {
        val record = field(0x09, "Mooshimeter".toByteArray()) + // complete local name
            field(0xFF, littleEndian(99))
        assertEquals(99, ScanRecordParser.parse(record).buildTime)
    }
}
