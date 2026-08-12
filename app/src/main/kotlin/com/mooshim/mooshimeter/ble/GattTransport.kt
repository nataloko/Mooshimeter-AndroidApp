package com.mooshim.mooshimeter.ble

import com.mooshim.meter.protocol.MeterLog
import com.mooshim.meter.protocol.TimedBytes
import com.mooshim.meter.protocol.Transport
import kotlinx.coroutines.flow.Flow

/**
 * The real meter behind the [Transport] seam.
 *
 * Deliberately thin: everything interesting — framing, reassembly, the value codec, ConfigTree
 * — lives above this line in `:protocol` and is exercised identically by `FakeMeterTransport`.
 * That is the whole point of putting the seam at 20-byte packets rather than at the device
 * object, as the vendor's own simulator did.
 */
class GattTransport(private val connection: GattConnection) : Transport {

    override val inbound: Flow<TimedBytes> = connection.notifications

    override suspend fun write(packet: ByteArray) {
        if (!connection.write(MeterGatt.METER_SERIN, packet)) {
            // No exception: every caller in MeterLink already has a timeout, and a failed write
            // should surface there as "the meter did not answer" rather than as a crash.
            MeterLog.current.w(TAG, "Write of ${packet.size} bytes did not complete")
        }
    }

    private companion object {
        const val TAG = "GattTransport"
    }
}
