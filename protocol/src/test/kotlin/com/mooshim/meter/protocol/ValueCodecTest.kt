package com.mooshim.meter.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ValueCodecTest {

    private fun decodeAfterOpcode(type: NodeType, bytes: ByteArray): NodeValue? {
        val buf = ValueCodec.buffer(bytes)
        return ValueCodec.decode(type, buf)
    }

    @Test
    fun `read request is the bare short code`() {
        assertArrayEquals(byteArrayOf(0x05), ValueCodec.encodeRead(5))
        assertArrayEquals(byteArrayOf(0x7F), ValueCodec.encodeRead(127))
    }

    @Test
    fun `write sets the high bit on the opcode`() {
        val out = ValueCodec.encodeWrite(0x05, NodeType.VAL_U8, NodeValue.IntVal(9))
        assertEquals(0x85.toByte(), out[0])
        assertEquals(9.toByte(), out[1])
    }

    @Test
    fun `short codes above 0x7F are rejected because 0x80 is the write flag`() {
        assertThrows(IllegalArgumentException::class.java) { ValueCodec.encodeRead(0x80) }
        assertThrows(IllegalArgumentException::class.java) {
            ValueCodec.encodeWrite(0x80, NodeType.VAL_U8, NodeValue.IntVal(0))
        }
    }

    @Test
    fun `multi-byte values are little-endian`() {
        val u16 = ValueCodec.encodeWrite(1, NodeType.VAL_U16, NodeValue.IntVal(0x1234))
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0x34, 0x12), u16)

        val u32 = ValueCodec.encodeWrite(1, NodeType.VAL_U32, NodeValue.IntVal(0x12345678))
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0x78, 0x56, 0x34, 0x12), u32)
    }

    @Test
    fun `signed integer types round-trip negative values`() {
        for (type in listOf(NodeType.VAL_S8, NodeType.VAL_S16, NodeType.VAL_S32)) {
            val original = when (type) {
                NodeType.VAL_S8 -> -128
                NodeType.VAL_S16 -> -32768
                else -> Int.MIN_VALUE
            }
            val encoded = ValueCodec.encodeWrite(1, type, NodeValue.IntVal(original))
            val decoded = decodeAfterOpcode(type, encoded.drop(1).toByteArray())
            assertEquals("round trip for $type", original, decoded?.asInt)
        }
    }

    /**
     * The Java widened every integer type with a signed `(int) b.get()` (ConfigTree.java:352),
     * so an unsigned 200 arrived as -56. Reading U8/U16 as unsigned is the correct meaning of
     * the type name; it differs only where the old behaviour was already wrong.
     */
    @Test
    fun `unsigned types decode above the signed range`() {
        assertEquals(200, decodeAfterOpcode(NodeType.VAL_U8, byteArrayOf(200.toByte()))?.asInt)
        assertEquals(
            65535,
            decodeAfterOpcode(NodeType.VAL_U16, byteArrayOf(0xFF.toByte(), 0xFF.toByte()))?.asInt,
        )
        // ...while the signed counterparts still wrap.
        assertEquals(-56, decodeAfterOpcode(NodeType.VAL_S8, byteArrayOf(200.toByte()))?.asInt)
    }

    /**
     * U32 stays signed, deliberately. ADMIN:CRC32 is read as U32 and written straight back as
     * a decimal string, which only round-trips if both ends treat it the same way.
     */
    @Test
    fun `u32 keeps the raw 32 bits so CRC values round-trip`() {
        val crc = -889275714 // 0xCAFEBABE as a signed Int
        val encoded = ValueCodec.encodeWrite(0, NodeType.VAL_U32, NodeValue.IntVal(crc))
        assertEquals(crc, decodeAfterOpcode(NodeType.VAL_U32, encoded.drop(1).toByteArray())?.asInt)
        assertEquals("cafebabe", Integer.toHexString(crc))
    }

    @Test
    fun `floats round-trip bit-exactly`() {
        for (f in listOf(0f, 1f, -1f, 3.14159f, Float.MIN_VALUE, Float.MAX_VALUE, -0.0f)) {
            val encoded = ValueCodec.encodeWrite(1, NodeType.VAL_FLT, NodeValue.FloatVal(f))
            val decoded = decodeAfterOpcode(NodeType.VAL_FLT, encoded.drop(1).toByteArray())
            assertEquals(
                "round trip for $f",
                f.toRawBits(),
                (decoded as NodeValue.FloatVal).value.toRawBits(),
            )
        }
    }

    /**
     * Pinned as literal bytes on purpose. The trailing NUL is not counted by the length
     * prefix (ConfigTree.java:213-220); anyone who "tidies" that away breaks this test and
     * is sent to read the comment on the constant.
     */
    @Test
    fun `string write appends an uncounted trailing NUL`() {
        val out = ValueCodec.encodeWrite(0x0A, NodeType.VAL_STR, NodeValue.StringVal("AB"))
        assertArrayEquals(
            byteArrayOf(
                0x8A.toByte(), // opcode with write flag
                0x02, 0x00, // length prefix: 2, little-endian
                0x41, 0x42, // "AB"
                0x00, // the extra byte the length does not declare
            ),
            out,
        )
        assertEquals(
            "constant and behaviour must agree",
            true,
            ValueCodec.STR_WRITE_APPENDS_TRAILING_NUL,
        )
    }

    @Test
    fun `string decode reads exactly the declared length`() {
        val payload = byteArrayOf(0x02, 0x00, 0x41, 0x42, 0x00)
        val buf = ValueCodec.buffer(payload)
        assertEquals("AB", ValueCodec.decode(NodeType.VAL_STR, buf)?.asString)
        // The trailing NUL is left in the stream, exactly as the Java left it.
        assertEquals(1, buf.remaining())
    }

    @Test
    fun `partial values decode to null and consume nothing`() {
        // Length says 4 bytes but only 2 have arrived.
        val partial = byteArrayOf(0x04, 0x00, 0x41, 0x42)
        val buf = ValueCodec.buffer(partial)
        assertNull(ValueCodec.decode(NodeType.VAL_STR, buf))
        assertEquals("must rewind so the next packet can retry", 0, buf.position())

        // Not even the length prefix yet.
        val tiny = ValueCodec.buffer(byteArrayOf(0x04))
        assertNull(ValueCodec.decode(NodeType.VAL_BIN, tiny))

        // Fixed-width types behave the same way.
        assertNull(decodeAfterOpcode(NodeType.VAL_U32, byteArrayOf(1, 2)))
    }

    @Test
    fun `payloads longer than 19 bytes are rejected rather than silently dropped`() {
        // 1 opcode + 2 length + 17 chars + 1 NUL = 21
        val tooLong = "x".repeat(17)
        val e = assertThrows(IllegalArgumentException::class.java) {
            ValueCodec.encodeWrite(1, NodeType.VAL_STR, NodeValue.StringVal(tooLong))
        }
        assertEquals(true, e.message!!.contains("19-byte limit"))

        // 15 characters is the longest that fits.
        val longest = "x".repeat(15)
        assertEquals(19, ValueCodec.encodeWrite(1, NodeType.VAL_STR, NodeValue.StringVal(longest)).size)
    }

    @Test
    fun `valueless node types cannot be written`() {
        for (type in listOf(NodeType.PLAIN, NodeType.LINK)) {
            assertThrows(IllegalArgumentException::class.java) {
                ValueCodec.encodeWrite(1, type, NodeValue.IntVal(0))
            }
        }
    }

    @Test
    fun `type mismatches are rejected at encode time`() {
        assertThrows(IllegalArgumentException::class.java) {
            ValueCodec.encodeWrite(1, NodeType.VAL_FLT, NodeValue.IntVal(1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ValueCodec.encodeWrite(1, NodeType.VAL_U8, NodeValue.StringVal("x"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ValueCodec.encodeWrite(1, NodeType.VAL_U8, NodeValue.IntVal(300))
        }
    }
}
