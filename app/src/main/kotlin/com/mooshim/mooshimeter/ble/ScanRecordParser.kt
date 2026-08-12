package com.mooshim.mooshimeter.ble

import java.util.UUID

/**
 * Parses raw BLE advertisement bytes.
 *
 * `ScanRecord` handles service UUIDs perfectly well on API 31, but it cannot give us the
 * meter's build time: the firmware puts a bare 4-byte little-endian UTC timestamp in AD type
 * 0xFF with no company identifier, whereas `getManufacturerSpecificData` is keyed by company
 * ID and would read the first two bytes as one. So that field is parsed by hand.
 *
 * Ported from `FilteredScanCallback` (legacy-app common/FilteredScanCallback.java:20-83).
 */
object ScanRecordParser {

    /** Incomplete list of 128-bit service class UUIDs. */
    private const val AD_TYPE_SERVICE_UUID_128 = 0x06

    /** Manufacturer-specific data, which is where the meter puts its build time. */
    private const val AD_TYPE_MANUFACTURER = 0xFF

    private const val UUID_BYTES = 16
    private const val BUILD_TIME_BYTES = 4

    data class Advertisement(
        val serviceUuids: List<UUID> = emptyList(),
        val buildTime: Int? = null,
    )

    /**
     * Walks the advertisement's AD structures, each `[length][type][payload]` where length
     * counts the type byte too.
     *
     * The original dropped a field whose payload ended exactly at the last byte of the record:
     * by the time it checked, `i` pointed at the payload and `field_length` had been
     * decremented to the payload length, so `i + field_length >= scanRecord.length`
     * (FilteredScanCallback.java:44, :72) is true precisely in that boundary case. Harmless in
     * practice because records are zero-padded to 31 bytes, but wrong; there is a test for it.
     */
    fun parse(record: ByteArray): Advertisement {
        val uuids = mutableListOf<UUID>()
        var buildTime: Int? = null

        var i = 0
        while (i < record.size) {
            val fieldLength = record[i].toInt() and 0xFF
            // A zero length is the zero padding that fills out the record.
            if (fieldLength == 0) break

            // The field spans record[i]..record[i + fieldLength]; stop if it is truncated.
            if (i + fieldLength >= record.size) break

            val type = record[i + 1].toInt() and 0xFF
            val payload = i + 2
            val payloadLength = fieldLength - 1

            when (type) {
                AD_TYPE_SERVICE_UUID_128 ->
                    if (payloadLength >= UUID_BYTES) uuids += uuidFromWireOrder(record, payload)

                AD_TYPE_MANUFACTURER ->
                    if (payloadLength >= BUILD_TIME_BYTES) buildTime = littleEndianInt(record, payload)
            }
            i += fieldLength + 1
        }
        return Advertisement(uuids, buildTime)
    }

    /**
     * BLE puts 128-bit UUIDs on the wire least significant byte first, so the 16 bytes are the
     * reverse of the UUID's canonical big-endian form.
     */
    private fun uuidFromWireOrder(bytes: ByteArray, offset: Int): UUID {
        var msb = 0L
        var lsb = 0L
        for (k in 15 downTo 8) msb = (msb shl 8) or (bytes[offset + k].toLong() and 0xFF)
        for (k in 7 downTo 0) lsb = (lsb shl 8) or (bytes[offset + k].toLong() and 0xFF)
        return UUID(msb, lsb)
    }

    private fun littleEndianInt(bytes: ByteArray, offset: Int): Int {
        var value = 0
        for (k in 3 downTo 0) value = (value shl 8) or (bytes[offset + k].toInt() and 0xFF)
        return value
    }
}
