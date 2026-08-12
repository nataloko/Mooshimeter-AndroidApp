package com.mooshim.meter.protocol

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FramingTest {

    private lateinit var log: RecordingLog

    /** Codes used across these tests. */
    private val types = mapOf(
        1 to NodeType.VAL_U8,
        2 to NodeType.VAL_FLT,
        3 to NodeType.VAL_STR,
        4 to NodeType.VAL_BIN,
        5 to NodeType.VAL_U32,
    )

    private fun reassembler() = PacketReassembler { types[it] }

    /** Builds a wire packet: sequence byte followed by payload. */
    private fun packet(seq: Int, vararg payload: Int): ByteArray =
        ByteArray(payload.size + 1).also {
            it[0] = seq.toByte()
            payload.forEachIndexed { i, b -> it[i + 1] = b.toByte() }
        }

    @Before
    fun installLog() {
        log = RecordingLog()
        MeterLog.current = log
    }

    @After
    fun removeLog() {
        MeterLog.current = NoopLog
    }

    // ---- PacketFramer ----

    @Test
    fun `framer prepends a free-running sequence byte`() {
        val framer = PacketFramer()
        assertArrayEquals(byteArrayOf(0, 0x41), framer.frame(byteArrayOf(0x41)))
        assertArrayEquals(byteArrayOf(1, 0x42), framer.frame(byteArrayOf(0x42)))
        assertArrayEquals(byteArrayOf(2, 0x43), framer.frame(byteArrayOf(0x43)))
    }

    @Test
    fun `framer sequence wraps at 256`() {
        val framer = PacketFramer()
        framer.reset(254)
        assertEquals(254.toByte(), framer.frame(byteArrayOf(0))[0])
        assertEquals(255.toByte(), framer.frame(byteArrayOf(0))[0])
        assertEquals(0.toByte(), framer.frame(byteArrayOf(0))[0])
    }

    @Test
    fun `framer rejects payloads that would overflow the packet`() {
        val framer = PacketFramer()
        framer.frame(ByteArray(19)) // exactly the limit
        try {
            framer.frame(ByteArray(20))
            error("expected a rejection")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("19-byte limit"))
        }
    }

    // ---- Reassembly ----

    @Test
    fun `first packet seeds the stream at whatever sequence number arrives`() {
        // Streams do not start at zero: the meter's counter is free-running from its boot.
        val updates = reassembler().onPacket(packet(0x77, 1, 42))
        assertEquals(listOf(NodeUpdate(1, NodeValue.IntVal(42))), updates)
    }

    @Test
    fun `out-of-order packets are held until the gap fills`() {
        val r = reassembler()
        assertEquals(listOf(NodeUpdate(1, NodeValue.IntVal(10))), r.onPacket(packet(0, 1, 10)))

        // Sequence 2 arrives before 1 and must not be parsed yet.
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(2, 1, 30)))
        assertEquals(1, r.heldPackets)

        // Filling the gap releases both, in order.
        assertEquals(
            listOf(NodeUpdate(1, NodeValue.IntVal(20)), NodeUpdate(1, NodeValue.IntVal(30))),
            r.onPacket(packet(1, 1, 20)),
        )
        assertEquals(0, r.heldPackets)
    }

    @Test
    fun `duplicate sequence numbers are discarded`() {
        val r = reassembler()
        r.onPacket(packet(0, 1, 10))
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(2, 1, 30)))
        // Same sequence number again, different payload: must be ignored, not overwrite.
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(2, 1, 99)))
        assertTrue(log.messages('e').any { it.contains("Repeated packet 2") })

        val released = r.onPacket(packet(1, 1, 20))
        assertEquals(
            listOf(NodeUpdate(1, NodeValue.IntVal(20)), NodeUpdate(1, NodeValue.IntVal(30))),
            released,
        )
    }

    @Test
    fun `sequence wrap from 0xFE through 0x00 is continuous`() {
        val r = reassembler()
        r.onPacket(packet(0xFE, 1, 1))
        r.onPacket(packet(0xFF, 1, 2))
        val updates = r.onPacket(packet(0x00, 1, 3))
        assertEquals(listOf(NodeUpdate(1, NodeValue.IntVal(3))), updates)
    }

    @Test
    fun `several records inside one packet are all parsed`() {
        val r = reassembler()
        val updates = r.onPacket(packet(0, 1, 10, 1, 20, 1, 30))
        assertEquals(
            listOf(
                NodeUpdate(1, NodeValue.IntVal(10)),
                NodeUpdate(1, NodeValue.IntVal(20)),
                NodeUpdate(1, NodeValue.IntVal(30)),
            ),
            updates,
        )
    }

    @Test
    fun `a float split across two packets reassembles`() {
        val r = reassembler()
        val bits = ValueCodec.encodeWrite(2, NodeType.VAL_FLT, NodeValue.FloatVal(1.5f))
        // opcode + first two value bytes, then the rest.
        assertEquals(
            emptyList<NodeUpdate>(),
            r.onPacket(packet(0, 2, bits[1].toInt(), bits[2].toInt())),
        )
        val updates = r.onPacket(packet(1, bits[3].toInt(), bits[4].toInt()))
        assertEquals(listOf(NodeUpdate(2, NodeValue.FloatVal(1.5f))), updates)
    }

    @Test
    fun `a string spanning three packets reassembles`() {
        val r = reassembler()
        val text = "MOOSHIMETER-01"
        val body = text.toByteArray(Charsets.ISO_8859_1)

        // [opcode][len lo][len hi][body...] chopped into 19-byte payloads.
        val stream = byteArrayOf(3, body.size.toByte(), 0) + body
        var seq = 0
        val updates = mutableListOf<NodeUpdate>()
        stream.toList().chunked(6).forEach { chunk ->
            updates += r.onPacket(packet(seq++, *chunk.map { it.toInt() }.toIntArray()))
        }
        assertEquals(listOf(NodeUpdate(3, NodeValue.StringVal(text))), updates)
    }

    /**
     * The log-download path: a large VAL_BIN arriving 19 bytes at a time. This is the case
     * the Java's per-byte ArrayList.remove(0) made quadratic.
     */
    @Test
    fun `a large binary blob reassembles across many packets`() {
        val r = reassembler()
        val blob = ByteArray(1000) { (it % 251).toByte() }
        val stream = byteArrayOf(4, (blob.size and 0xFF).toByte(), (blob.size shr 8).toByte()) + blob

        var seq = 0
        val updates = mutableListOf<NodeUpdate>()
        stream.toList().chunked(19).forEach { chunk ->
            updates += r.onPacket(packet(seq++ and 0xFF, *chunk.map { it.toInt() }.toIntArray()))
        }

        assertEquals(1, updates.size)
        assertArrayEquals(blob, updates.single().value.asBytes)
    }

    @Test
    fun `a value split across the length prefix itself reassembles`() {
        val r = reassembler()
        // opcode and only the low half of the 16-bit length.
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(0, 3, 2)))
        val updates = r.onPacket(packet(1, 0, 0x41, 0x42))
        assertEquals(listOf(NodeUpdate(3, NodeValue.StringVal("AB"))), updates)
    }

    @Test
    fun `an unrecognized shortcode drops the buffer and recovers on the next packet`() {
        val r = reassembler()
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(0, 99, 1, 2, 3)))
        assertTrue(log.messages('e').any { it.contains("Unrecognized shortcode 99") })
        assertEquals(0, r.bufferedBytes)

        // The stream resyncs: the next well-formed packet parses normally.
        assertEquals(listOf(NodeUpdate(1, NodeValue.IntVal(7))), r.onPacket(packet(1, 1, 7)))
    }

    /**
     * 0x80 is the write flag, so it must never appear inbound. The Java read the opcode as a
     * signed byte, so this landed in the "unrecognized shortcode" branch by accident rather
     * than being identified.
     */
    @Test
    fun `an inbound opcode carrying the write flag is reported as such`() {
        val r = reassembler()
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(0, 0x81, 5)))
        assertTrue(log.messages('e').any { it.contains("write flag") })
        assertEquals(0, r.bufferedBytes)
    }

    @Test
    fun `underflow waits for more data instead of discarding it`() {
        val r = reassembler()
        // A U32 opcode with only two of its four bytes.
        assertEquals(emptyList<NodeUpdate>(), r.onPacket(packet(0, 5, 0x78, 0x56)))
        assertEquals("bytes must be retained", 3, r.bufferedBytes)

        val updates = r.onPacket(packet(1, 0x34, 0x12))
        assertEquals(listOf(NodeUpdate(5, NodeValue.IntVal(0x12345678))), updates)
    }

    @Test
    fun `reset clears held packets and stream position`() {
        val r = reassembler()
        r.onPacket(packet(0, 1, 1))
        r.onPacket(packet(5, 1, 2)) // held, out of order
        assertEquals(1, r.heldPackets)

        r.reset()
        assertEquals(0, r.heldPackets)
        assertEquals(0, r.bufferedBytes)
        // A fresh stream starts wherever the next packet says.
        assertEquals(listOf(NodeUpdate(1, NodeValue.IntVal(3))), r.onPacket(packet(200, 1, 3)))
    }
}
