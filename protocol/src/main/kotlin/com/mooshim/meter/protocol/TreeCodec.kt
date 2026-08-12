package com.mooshim.meter.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Decodes the config tree blob the meter serves from ADMIN:TREE.
 *
 * Format: a raw zlib stream whose plaintext is a recursive, little-endian encoding of
 *
 * ```
 * u8    node type
 * u8    name length
 * u8[]  name (ASCII, no terminator)
 * u8    child count
 * ...   that many child nodes, same encoding
 * ```
 *
 * `ConfigTree.java:566-590`.
 */
object TreeCodec {

    /**
     * The CRC the meter reports is computed over the **compressed** blob, not the plaintext
     * (`ConfigTree.java:530-532`). Getting this wrong means the tree cache never hits and,
     * worse, the confirmation written back to ADMIN:CRC32 disagrees with the meter.
     */
    fun crc32(compressed: ByteArray): Int {
        val crc = CRC32()
        crc.update(compressed)
        return crc.value.toInt()
    }

    /** Cache key for a tree blob. `ConfigTree.java:452-454`. */
    fun cacheKey(crc: Int): String = "TREE-CRC-" + Integer.toHexString(crc)

    /**
     * Inflates a raw zlib blob.
     *
     * The Java inflated into a fixed 2000-byte array with a "FIXME: How do I know how much to
     * allocate?" comment (`ConfigTree.java:582`) and silently truncated anything larger. This
     * streams instead: identical output below 2000 bytes, correct above it.
     */
    fun inflate(compressed: ByteArray): ByteArray = try {
        InflaterInputStream(compressed.inputStream(), Inflater()).use { input ->
            ByteArrayOutputStream(4096).also { input.copyTo(it) }.toByteArray()
        }
    } catch (e: Exception) {
        throw ConfigTreeException("Could not inflate the config tree blob", e)
    }

    /** Inflates and parses a blob into a node graph. */
    fun decodeTree(compressed: ByteArray): ConfigNode {
        val plain = inflate(compressed)
        val buf = ValueCodec.buffer(plain)
        val root = try {
            decodeNode(buf, depth = 0)
        } catch (e: DataFormatException) {
            throw ConfigTreeException("Malformed config tree", e)
        }
        if (buf.hasRemaining()) {
            MeterLog.current.w(
                TAG,
                "${buf.remaining()} trailing bytes after the config tree; ignoring them",
            )
        }
        return root
    }

    private fun decodeNode(buf: ByteBuffer, depth: Int): ConfigNode {
        if (depth > MAX_DEPTH) {
            throw ConfigTreeException("Config tree nests deeper than $MAX_DEPTH; refusing to recurse")
        }
        require(buf.remaining() >= 2) { "Truncated node header" }

        val typeWire = buf.get().toInt() and 0xFF
        val type = NodeType.fromWire(typeWire)
            ?: throw ConfigTreeException("Unknown node type $typeWire at offset ${buf.position() - 1}")

        val nameLength = buf.get().toInt() and 0xFF
        require(buf.remaining() >= nameLength + 1) { "Truncated node name" }
        val nameBytes = ByteArray(nameLength).also { buf.get(it) }
        val name = String(nameBytes, Charsets.ISO_8859_1)

        val childCount = buf.get().toInt() and 0xFF
        val children = ArrayList<ConfigNode>(childCount)
        repeat(childCount) { children += decodeNode(buf, depth + 1) }

        return ConfigNode(type, name, children)
    }

    /**
     * Inverse of [decodeNode]. Not used to talk to a meter — the phone never uploads a tree —
     * but the simulator needs it to serve one, and it makes the decoder round-trip testable.
     */
    fun encodeNodes(root: ConfigNode): ByteArray {
        val out = ByteArrayOutputStream()
        fun write(node: ConfigNode) {
            val nameBytes = node.name.toByteArray(Charsets.ISO_8859_1)
            require(nameBytes.size <= 0xFF) { "Node name '${node.name}' is too long to encode" }
            require(node.children.size <= 0xFF) { "Node '${node.name}' has too many children" }
            out.write(node.type.wire)
            out.write(nameBytes.size)
            out.write(nameBytes)
            out.write(node.children.size)
            node.children.forEach(::write)
        }
        write(root)
        return out.toByteArray()
    }

    /** Deflates a plaintext tree encoding, for the simulator. */
    fun deflate(plain: ByteArray): ByteArray {
        val deflater = java.util.zip.Deflater()
        deflater.setInput(plain)
        deflater.finish()
        val out = ByteArrayOutputStream(plain.size)
        val chunk = ByteArray(1024)
        while (!deflater.finished()) {
            out.write(chunk, 0, deflater.deflate(chunk))
        }
        deflater.end()
        return out.toByteArray()
    }

    private const val TAG = "TreeCodec"
    private const val MAX_DEPTH = 32
}
