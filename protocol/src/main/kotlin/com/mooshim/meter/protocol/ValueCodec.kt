package com.mooshim.meter.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Encodes commands to the meter and decodes values coming back.
 *
 * Everything on this wire is little-endian (`ConfigTree.java:57-62`).
 */
object ValueCodec {

    /** A write is signalled by ORing the short code with this. `ConfigTree.java:189`. */
    const val WRITE_FLAG = 0x80

    /**
     * Because 0x80 is the write flag, short codes are structurally limited to 0x00..0x7F,
     * which caps a config tree at 128 addressable nodes. The tree loader enforces this.
     */
    const val MAX_SHORT_CODE = 0x7F
    const val MAX_CODED_NODES = MAX_SHORT_CODE + 1

    /** One sequence byte plus payload must fit a 20-byte ATT packet. `ConfigTree.java:489`. */
    const val MAX_PAYLOAD = 19

    /**
     * The Java writes a STR as `[len:u16][bytes][0x00]`, where the trailing NUL is *not*
     * counted by the length prefix (`ConfigTree.java:213-220`), while the read path consumes
     * exactly `len` bytes. Preserved verbatim: this is what has shipped for a decade and the
     * firmware evidently expects it.
     *
     * Only CH-name writes use it. Verify the round trip on hardware before flipping this.
     */
    const val STR_WRITE_APPENDS_TRAILING_NUL = true

    /**
     * Latin-1 both ways. The Java encoded with `(byte) c` (Latin-1) but decoded with the
     * platform charset (UTF-8 on Android) — an asymmetry that is invisible for the ASCII
     * the meter actually uses. Using one charset for both removes the trap.
     */
    private val CHARSET = StandardCharsets.ISO_8859_1

    fun buffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    /** A read request is the bare short code. `ConfigTree.java:249`. */
    fun encodeRead(code: Int): ByteArray {
        requireValidCode(code)
        return byteArrayOf(code.toByte())
    }

    /**
     * A notification travelling meter to phone: `[code][value...]`, no write flag.
     *
     * Note this does *not* append the trailing NUL that [encodeWrite] adds to strings. The
     * decoder consumes exactly the declared length, so a meter that sent the extra byte would
     * desync the stream — the asymmetry only exists in the phone-to-meter direction.
     *
     * Used by the simulator. Notifications are longer than one packet for strings and blobs,
     * so the caller is responsible for chunking.
     */
    fun encodeNotification(code: Int, type: NodeType, value: NodeValue): ByteArray {
        requireValidCode(code)
        val body = encodeValue(type, value, appendStringNul = false)
        return ByteArray(1 + body.size).also {
            it[0] = code.toByte()
            body.copyInto(it, 1)
        }
    }

    /** A write is `[code or 0x80][value...]`, little-endian. `ConfigTree.java:187-231`. */
    fun encodeWrite(code: Int, type: NodeType, value: NodeValue): ByteArray {
        requireValidCode(code)
        require(type != NodeType.VAL_BIN) {
            // The Java logged "Not implemented yet" and sent nothing; a blob would not fit a
            // 19-byte payload anyway, and there is no multi-packet write in this protocol.
            "Writing VAL_BIN is not supported by this protocol"
        }
        val body = encodeValue(type, value, appendStringNul = STR_WRITE_APPENDS_TRAILING_NUL)
        val out = ByteArray(1 + body.size)
        out[0] = (code or WRITE_FLAG).toByte()
        body.copyInto(out, 1)
        require(out.size <= MAX_PAYLOAD) {
            // The Java logged and silently dropped these (ConfigTree.java:489-493). Throwing
            // is better: a dropped write shows up later as a value that never changed.
            "Payload of ${out.size} bytes exceeds the $MAX_PAYLOAD-byte limit; " +
                "there is no multi-packet write in this protocol"
        }
        return out
    }

    private fun encodeValue(
        type: NodeType,
        value: NodeValue,
        appendStringNul: Boolean,
    ): ByteArray = when (type) {
        NodeType.PLAIN, NodeType.LINK ->
            throw IllegalArgumentException("$type takes no payload")

        NodeType.CHOOSER, NodeType.VAL_U8, NodeType.VAL_S8 -> {
            val v = requireInt(type, value)
            require(v in -128..255) { "$type value $v does not fit one byte" }
            byteArrayOf(v.toByte())
        }

        NodeType.VAL_U16, NodeType.VAL_S16 -> {
            val v = requireInt(type, value)
            require(v in -32768..65535) { "$type value $v does not fit two bytes" }
            ByteArray(2).also { buffer(it).putShort(v.toShort()) }
        }

        NodeType.VAL_U32, NodeType.VAL_S32 ->
            ByteArray(4).also { buffer(it).putInt(requireInt(type, value)) }

        NodeType.VAL_FLT -> {
            val v = (value as? NodeValue.FloatVal)?.value
                ?: throw IllegalArgumentException("$type needs a FloatVal, got $value")
            ByteArray(4).also { buffer(it).putFloat(v) }
        }

        NodeType.VAL_STR -> {
            val s = (value as? NodeValue.StringVal)?.value
                ?: throw IllegalArgumentException("$type needs a StringVal, got $value")
            val body = s.toByteArray(CHARSET)
            val extra = if (appendStringNul) 1 else 0
            ByteArray(2 + body.size + extra).also { out ->
                val b = buffer(out)
                b.putShort(body.size.toShort())
                b.put(body)
                // The length prefix deliberately does not count this byte. See the constant.
                if (appendStringNul) b.put(0)
            }
        }

        NodeType.VAL_BIN -> {
            // The phone never writes a blob — ConfigTree.java logged "Not implemented yet" and
            // sent nothing. The meter does send them (ADMIN:TREE, LOG:STREAM:DATA), so the
            // notification direction has to encode them.
            val body = (value as? NodeValue.BytesVal)?.value
                ?: throw IllegalArgumentException("$type needs a BytesVal, got $value")
            ByteArray(2 + body.size).also { out ->
                val b = buffer(out)
                b.putShort(body.size.toShort())
                b.put(body)
            }
        }
    }

    /**
     * Decodes one value from [buf], which must be positioned just past the opcode.
     *
     * Returns null when the aggregate buffer does not yet hold the whole value, in which case
     * the caller must leave the bytes in place and wait for the next packet — that is how
     * multi-packet strings and blobs reassemble (`ConfigTree.java:362-379`).
     */
    fun decode(type: NodeType, buf: ByteBuffer): NodeValue? = when (type) {
        NodeType.PLAIN, NodeType.LINK -> {
            MeterLog.current.e(TAG, "Notification for a $type node, which has no value")
            null
        }

        // Unsigned as the type name says. The Java widened with a signed `(int) b.get()`
        // (ConfigTree.java:352), so a U8 of 200 arrived as -56. No node in the observed tree
        // carries a value >= 0x80, so this differs only where the old code was already wrong.
        NodeType.VAL_U8 -> take(buf, 1) { NodeValue.IntVal(it.get().toInt() and 0xFF) }
        NodeType.CHOOSER -> take(buf, 1) { NodeValue.IntVal(it.get().toInt() and 0xFF) }
        NodeType.VAL_S8 -> take(buf, 1) { NodeValue.IntVal(it.get().toInt()) }

        NodeType.VAL_U16 -> take(buf, 2) { NodeValue.IntVal(it.getShort().toInt() and 0xFFFF) }
        NodeType.VAL_S16 -> take(buf, 2) { NodeValue.IntVal(it.getShort().toInt()) }

        // Both widths are the same 32 bits in a signed Kotlin Int. Keeping U32 signed matches
        // the Java exactly and matters: ADMIN:CRC32 is read as U32 and written straight back
        // as a decimal string, which only round-trips if both ends agree it is signed.
        NodeType.VAL_U32, NodeType.VAL_S32 -> take(buf, 4) { NodeValue.IntVal(it.getInt()) }

        NodeType.VAL_FLT -> take(buf, 4) { NodeValue.FloatVal(it.getFloat()) }

        NodeType.VAL_STR -> takeLengthPrefixed(buf) { NodeValue.StringVal(String(it, CHARSET)) }
        NodeType.VAL_BIN -> takeLengthPrefixed(buf) { NodeValue.BytesVal(it) }
    }

    private inline fun take(buf: ByteBuffer, size: Int, decode: (ByteBuffer) -> NodeValue): NodeValue? =
        if (buf.remaining() < size) null else decode(buf)

    private inline fun takeLengthPrefixed(buf: ByteBuffer, decode: (ByteArray) -> NodeValue): NodeValue? {
        if (buf.remaining() < 2) return null
        val mark = buf.position()
        val length = buf.getShort().toInt() and 0xFFFF
        if (buf.remaining() < length) {
            buf.position(mark) // leave the length prefix in place for the next attempt
            return null
        }
        val body = ByteArray(length)
        buf.get(body)
        return decode(body)
    }

    private fun requireInt(type: NodeType, value: NodeValue): Int =
        (value as? NodeValue.IntVal)?.value
            ?: throw IllegalArgumentException("$type needs an IntVal, got $value")

    private fun requireValidCode(code: Int) {
        require(code in 0..MAX_SHORT_CODE) {
            "Short code $code is outside 0..$MAX_SHORT_CODE; 0x80 is reserved as the write flag"
        }
    }

    private const val TAG = "ValueCodec"
}
