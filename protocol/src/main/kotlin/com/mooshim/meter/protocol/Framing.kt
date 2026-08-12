package com.mooshim.meter.protocol

/**
 * Adds the outgoing sequence byte.
 *
 * Every packet is `[seq][payload <= 19]`, with seq free-running mod 256.
 * `ConfigTree.java:488-500`.
 */
class PacketFramer {
    private var seq = 0

    fun frame(payload: ByteArray): ByteArray {
        require(payload.size <= ValueCodec.MAX_PAYLOAD) {
            "Payload of ${payload.size} bytes exceeds the ${ValueCodec.MAX_PAYLOAD}-byte limit"
        }
        val out = ByteArray(payload.size + 1)
        out[0] = seq.toByte()
        seq = (seq + 1) and 0xFF
        payload.copyInto(out, destinationOffset = 1)
        return out
    }

    /** Test/simulator hook so both ends can start from a known sequence number. */
    fun reset(next: Int = 0) {
        seq = next and 0xFF
    }
}

/**
 * A byte FIFO with O(1) amortised consumption.
 *
 * The Java aggregated into an `ArrayList<Byte>` and consumed with `remove(0)` per byte
 * (`ConfigTree.java:317`, `:397-400`), copying the whole list for every byte of every packet.
 * That is quadratic, and it sits directly on the log-download path where megabytes arrive
 * 19 bytes at a time.
 */
internal class ByteQueue(initialCapacity: Int = 256) {
    private var buffer = ByteArray(initialCapacity)
    private var start = 0
    private var end = 0

    val size: Int get() = end - start

    fun append(bytes: ByteArray, from: Int = 0) {
        val count = bytes.size - from
        if (count <= 0) return
        ensure(count)
        bytes.copyInto(buffer, end, from, bytes.size)
        end += count
    }

    /** A copy of the pending bytes, for handing to a ByteBuffer. */
    fun peek(): ByteArray = buffer.copyOfRange(start, end)

    fun consume(count: Int) {
        require(count in 0..size) { "Cannot consume $count of $size bytes" }
        start += count
        if (start == end) {
            start = 0
            end = 0
        }
    }

    fun clear() {
        start = 0
        end = 0
    }

    private fun ensure(extra: Int) {
        if (end + extra <= buffer.size) return
        if (size + extra <= buffer.size) {
            // Compact in place rather than grow.
            buffer.copyInto(buffer, 0, start, end)
            end -= start
            start = 0
            return
        }
        var capacity = buffer.size * 2
        while (capacity < size + extra) capacity *= 2
        buffer = buffer.copyInto(ByteArray(capacity), 0, start, end)
        end -= start
        start = 0
    }
}

/**
 * Reorders incoming packets by sequence number and parses the reassembled byte stream into
 * node updates.
 *
 * Ported from `ConfigTree.serout_callback` and `interpretAggregate`
 * (legacy-app ConfigTree.java:325-446).
 *
 * [typeForCode] is supplied rather than a whole tree so this stays testable in isolation and
 * so it keeps working while the tree is being swapped out mid-connection.
 */
class PacketReassembler(
    private val typeForCode: (Int) -> NodeType?,
) {
    private val pending = HashMap<Int, ByteArray>()
    private val aggregate = ByteQueue()
    private var expectedSeq = UNSTARTED

    /** Feeds one raw notification; returns whatever node updates that completed. */
    fun onPacket(packet: ByteArray): List<NodeUpdate> {
        if (packet.isEmpty()) {
            MeterLog.current.w(TAG, "Empty packet")
            return emptyList()
        }
        val seq = packet[0].toInt() and 0xFF

        if (expectedSeq == UNSTARTED) {
            // Whatever arrives first defines the stream position. ConfigTree.java:429-435.
            expectedSeq = seq
        }

        if (pending.containsKey(seq)) {
            MeterLog.current.e(TAG, "Repeated packet $seq; discarding")
            return emptyList()
        }
        pending[seq] = packet

        val updates = mutableListOf<NodeUpdate>()
        while (true) {
            val next = pending.remove(expectedSeq) ?: break
            aggregate.append(next, from = 1)
            expectedSeq = (expectedSeq + 1) and 0xFF
            updates += parseAggregate()
        }
        return updates
    }

    /**
     * Pulls as many complete `[opcode][value]` records out of the aggregate as it holds.
     *
     * A partially-arrived value is left in place: that is exactly how a VAL_STR or VAL_BIN
     * spanning several packets reassembles (`ConfigTree.java:362-379`).
     */
    private fun parseAggregate(): List<NodeUpdate> {
        val updates = mutableListOf<NodeUpdate>()

        while (aggregate.size > 0) {
            val bytes = aggregate.peek()
            val buf = ValueCodec.buffer(bytes)
            val opcode = buf.get().toInt() and 0xFF

            if (opcode and ValueCodec.WRITE_FLAG != 0) {
                // 0x80 marks a write, so it must never appear on an inbound notification.
                // The Java read the opcode as a *signed* byte (ConfigTree.java:337), so this
                // case silently fell through to "unrecognized shortcode" instead.
                MeterLog.current.e(TAG, "Notification carries the write flag (opcode $opcode); resyncing")
                aggregate.clear()
                return updates
            }

            val type = typeForCode(opcode)
            if (type == null) {
                // Length is unknowable without the type, so there is no way to skip just this
                // record. Drop everything buffered and resync on the next packet.
                MeterLog.current.e(TAG, "Unrecognized shortcode $opcode; dropping ${aggregate.size} buffered bytes")
                aggregate.clear()
                return updates
            }

            val value = try {
                ValueCodec.decode(type, buf)
            } catch (e: java.nio.BufferUnderflowException) {
                MeterLog.current.d(TAG, "Underflow; waiting for more packets")
                null
            }

            if (value == null) {
                // Incomplete, or a node type that carries no value. Either way, stop.
                if (!type.needsShortCode) {
                    MeterLog.current.e(TAG, "Notification for valueless node type $type; resyncing")
                    aggregate.clear()
                }
                return updates
            }

            updates += NodeUpdate(opcode, value)
            aggregate.consume(buf.position())
        }
        return updates
    }

    /** Drops all buffered state, e.g. on reconnect. */
    fun reset() {
        pending.clear()
        aggregate.clear()
        expectedSeq = UNSTARTED
    }

    internal val bufferedBytes: Int get() = aggregate.size
    internal val heldPackets: Int get() = pending.size

    private companion object {
        const val TAG = "PacketReassembler"
        const val UNSTARTED = -1
    }
}
