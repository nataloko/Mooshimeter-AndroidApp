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

    /**
     * Two advertisements captured off the air on a Pixel 8a, from devices that are emphatically
     * not meters. Both are dominated by AD type 0x16 (service data), which is what nearly every
     * BLE sensor in a house emits; neither carries a 0xFF field. Pinned because a walker that
     * mis-steps on a length byte tends to land inside a payload and read a plausible-looking
     * integer out of it — which would show up as a phantom firmware date on a stranger's
     * thermometer rather than as a crash.
     *
     * The thermometer's 32 bytes are not a typo: `ScanRecord.getBytes()` hands back the
     * advertisement *and* the scan response concatenated, so a record can reach 62 bytes. Its
     * name field also ends on the very last byte, which is exactly the boundary case the
     * original dropped.
     */
    @Test
    fun `real captured advertisements from non-meters yield nothing`() {
        // ATC_1C62EF#2B — an ATC-firmware BLE thermometer, advertisement plus scan response.
        val thermometer = hex(
            "0201060D16D2FC4000410CC60A100011010E094154435F314336324546233242",
        )
        // TimeBox-Evo-light — flags plus a complete local name, zero-padded by the radio.
        val lamp = hex("020102120954696D65426F782D45766F2D6C69676874") + ByteArray(9)

        for (record in listOf(thermometer, lamp)) {
            val parsed = ScanRecordParser.parse(record)
            assertEquals(emptyList<java.util.UUID>(), parsed.serviceUuids)
            assertEquals(null, parsed.buildTime)
        }
    }

    /** The same thermometer record, with the name proving the walk reached the final byte. */
    @Test
    fun `a captured record whose last field ends on the last byte is fully walked`() {
        val thermometer = hex(
            "0201060D16D2FC4000410CC60A100011010E094154435F314336324546233242",
        )
        assertEquals(32, thermometer.size)
        // Type 0x09 at offset 18, 13 bytes of payload ending on byte 31.
        assertEquals("ATC_1C62EF#2B", String(thermometer, 19, 13))
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
