package com.mooshim.meter.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeCodecTest {

    private fun sampleTree(): ConfigNode = ConfigNode(
        NodeType.PLAIN, "",
        listOf(
            ConfigNode(
                NodeType.PLAIN, "ADMIN",
                listOf(
                    ConfigNode(NodeType.VAL_U32, "CRC32"),
                    ConfigNode(NodeType.VAL_BIN, "TREE"),
                    ConfigNode(NodeType.VAL_STR, "DIAGNOSTIC"),
                ),
            ),
            ConfigNode(
                NodeType.PLAIN, "CH1",
                listOf(
                    ConfigNode(
                        NodeType.CHOOSER, "MAPPING",
                        listOf(ConfigNode(NodeType.PLAIN, "CURRENT"), ConfigNode(NodeType.PLAIN, "TEMP")),
                    ),
                    ConfigNode(NodeType.VAL_FLT, "VALUE"),
                    ConfigNode(NodeType.VAL_U8, "RANGE_I"),
                ),
            ),
            ConfigNode(NodeType.VAL_FLT, "BAT_V"),
        ),
    )

    @Test
    fun `node encoding round-trips through deflate and inflate`() {
        val original = sampleTree()
        val blob = TreeCodec.deflate(TreeCodec.encodeNodes(original))
        val decoded = TreeCodec.decodeTree(blob)

        fun assertSame(a: ConfigNode, b: ConfigNode, path: String) {
            assertEquals("type at $path", a.type, b.type)
            assertEquals("name at $path", a.name, b.name)
            assertEquals("child count at $path", a.children.size, b.children.size)
            a.children.zip(b.children).forEach { (x, y) -> assertSame(x, y, "$path/${x.name}") }
        }
        assertSame(original, decoded, "")
    }

    @Test
    fun `a decoded tree numbers the same as the original`() {
        val original = ConfigTree(sampleTree())
        val decoded = ConfigTree(TreeCodec.decodeTree(TreeCodec.deflate(TreeCodec.encodeNodes(sampleTree()))))

        assertEquals(original.codedNodes.size, decoded.codedNodes.size)
        for ((code, node) in original.codedNodes) {
            assertEquals("code $code", node.path, decoded.nodeByCode(code)!!.path)
        }
    }

    @Test
    fun `the plaintext node encoding has the documented layout`() {
        // A single VAL_U8 node named "AB" with no children.
        val encoded = TreeCodec.encodeNodes(ConfigNode(NodeType.VAL_U8, "AB"))
        assertArrayEquals(
            byteArrayOf(
                3, // NodeType.VAL_U8.wire
                2, // name length
                0x41, 0x42, // "AB"
                0, // child count
            ),
            encoded,
        )
    }

    /**
     * The CRC is over the *compressed* blob (ConfigTree.java:530-532). If this were computed
     * over the plaintext, the cache would never hit and the value written back to
     * ADMIN:CRC32 would disagree with the meter.
     */
    @Test
    fun `crc32 is computed over the compressed blob`() {
        val plain = TreeCodec.encodeNodes(sampleTree())
        val blob = TreeCodec.deflate(plain)

        val overCompressed = TreeCodec.crc32(blob)
        val overPlain = TreeCodec.crc32(plain)
        assertTrue("the two must differ or this test proves nothing", overCompressed != overPlain)

        val expected = java.util.zip.CRC32().apply { update(blob) }.value.toInt()
        assertEquals(expected, overCompressed)
    }

    @Test
    fun `cache key is the lowercase hex of the crc`() {
        assertEquals("TREE-CRC-cafebabe", TreeCodec.cacheKey(-889275714))
        assertEquals("TREE-CRC-0", TreeCodec.cacheKey(0))
    }

    /**
     * The Java inflated into a fixed 2000-byte buffer with a FIXME asking how much to
     * allocate, and silently truncated anything larger.
     */
    @Test
    fun `inflate handles blobs larger than the old fixed 2000-byte buffer`() {
        val big = ByteArray(8000) { (it % 97).toByte() }
        val inflated = TreeCodec.inflate(TreeCodec.deflate(big))
        assertEquals(8000, inflated.size)
        assertArrayEquals(big, inflated)
    }

    @Test
    fun `corrupt blobs raise a typed error rather than a zip exception`() {
        val e = assertThrows(ConfigTreeException::class.java) {
            TreeCodec.decodeTree(byteArrayOf(1, 2, 3, 4, 5))
        }
        assertTrue(e.message!!.contains("inflate"))
    }

    @Test
    fun `an unknown node type is rejected with its offset`() {
        val bogus = TreeCodec.deflate(byteArrayOf(99, 1, 0x41, 0))
        val e = assertThrows(ConfigTreeException::class.java) { TreeCodec.decodeTree(bogus) }
        assertTrue(e.message!!.contains("Unknown node type 99"))
    }

    @Test
    fun `a truncated tree is rejected rather than yielding a partial graph`() {
        // Declares two children but supplies none.
        val truncated = TreeCodec.deflate(byteArrayOf(0, 1, 0x41, 2))
        assertThrows(Exception::class.java) { TreeCodec.decodeTree(truncated) }
    }
}
