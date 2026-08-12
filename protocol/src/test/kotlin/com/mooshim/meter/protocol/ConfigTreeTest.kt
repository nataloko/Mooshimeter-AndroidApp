package com.mooshim.meter.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTreeTest {

    private fun plain(name: String, vararg children: ConfigNode) =
        ConfigNode(NodeType.PLAIN, name, children.toList())

    private fun value(type: NodeType, name: String) = ConfigNode(type, name)

    /**
     * The tree every firmware guarantees. These three codes are relied on before the real
     * tree has been downloaded, so they are pinned.
     */
    @Test
    fun `bootstrap tree assigns CRC32 TREE DIAGNOSTIC as codes 0 1 2`() {
        val tree = ConfigTree()
        assertEquals(0, tree.node("ADMIN:CRC32")!!.code)
        assertEquals(1, tree.node("ADMIN:TREE")!!.code)
        assertEquals(2, tree.node("ADMIN:DIAGNOSTIC")!!.code)
        assertEquals(3, tree.codedNodes.size)
    }

    /**
     * The single most important invariant in the protocol: short codes are never transmitted,
     * both sides derive them from tree order. Depth-first, pre-order, self before children.
     */
    @Test
    fun `short codes are assigned depth-first pre-order`() {
        val root = plain(
            "",
            plain(
                "A",
                value(NodeType.VAL_U8, "A1"),
                plain("A2", value(NodeType.VAL_U8, "A2a")),
                value(NodeType.VAL_U8, "A3"),
            ),
            value(NodeType.VAL_U8, "B"),
        )
        val tree = ConfigTree(root)

        // PLAIN nodes are skipped entirely; the rest number consecutively in walk order.
        assertEquals(0, tree.node("A:A1")!!.code)
        assertEquals(1, tree.node("A:A2:A2a")!!.code)
        assertEquals(2, tree.node("A:A3")!!.code)
        assertEquals(3, tree.node("B")!!.code)

        assertEquals(ConfigNode.NO_CODE, tree.node("A")!!.code)
        assertEquals(ConfigNode.NO_CODE, tree.node("A:A2")!!.code)
    }

    @Test
    fun `a CHOOSER is addressable but its PLAIN choices are not`() {
        val root = plain(
            "",
            ConfigNode(
                NodeType.CHOOSER, "MAPPING",
                listOf(plain("CURRENT"), plain("TEMP"), plain("AUX_V")),
            ),
        )
        val tree = ConfigTree(root)
        assertEquals(0, tree.node("MAPPING")!!.code)
        assertEquals(ConfigNode.NO_CODE, tree.node("MAPPING:CURRENT")!!.code)
        assertEquals(1, tree.codedNodes.size)
    }

    @Test
    fun `paths resolve by colon-separated name and miss cleanly`() {
        val tree = ConfigTree()
        assertNotNull(tree.node("ADMIN"))
        assertNotNull(tree.node("ADMIN:CRC32"))
        assertNull(tree.node("ADMIN:NOPE"))
        assertNull(tree.node("NOPE:CRC32"))
        assertEquals(tree.root, tree.node(""))
    }

    @Test
    fun `path reports the full colon path excluding the empty root`() {
        val tree = ConfigTree()
        assertEquals("ADMIN:CRC32", tree.node("ADMIN:CRC32")!!.path)
        assertEquals("ADMIN", tree.node("ADMIN")!!.path)
        assertEquals("", tree.root.path)
    }

    /**
     * Codes past 0x7F collide with the write flag, so such a tree cannot be driven at all.
     * Failing loudly beats truncating and mis-decoding every notification afterwards.
     */
    @Test
    fun `a tree with more than 128 addressable nodes is rejected`() {
        val tooMany = (0..128).map { value(NodeType.VAL_U8, "N$it") }
        val e = assertThrows(ConfigTreeException::class.java) {
            ConfigTree(plain("", *tooMany.toTypedArray()))
        }
        assertTrue(e.message!!.contains("129"))
        assertTrue(e.message!!.contains("128"))

        // Exactly 128 is fine — 0x00 through 0x7F.
        val exactly = (0..127).map { value(NodeType.VAL_U8, "N$it") }
        val tree = ConfigTree(plain("", *exactly.toTypedArray()))
        assertEquals(128, tree.codedNodes.size)
        assertEquals(127, tree.node("N127")!!.code)
    }

    @Test
    fun `replacing the root renumbers everything`() {
        val tree = ConfigTree()
        assertEquals(3, tree.codedNodes.size)

        tree.replaceRoot(
            plain(
                "",
                plain("ADMIN", value(NodeType.VAL_U32, "CRC32"), value(NodeType.VAL_BIN, "TREE")),
                value(NodeType.VAL_FLT, "BAT_V"),
            ),
        )
        assertEquals(3, tree.codedNodes.size)
        assertEquals(0, tree.node("ADMIN:CRC32")!!.code)
        assertEquals(2, tree.node("BAT_V")!!.code)
        assertNull(tree.node("ADMIN:DIAGNOSTIC"))
    }

    @Test
    fun `chooser resolves to the selected child and defaults to the first`() {
        val root = plain(
            "",
            ConfigNode(
                NodeType.CHOOSER, "RATE",
                listOf(plain("125"), plain("250"), plain("500")),
            ),
        )
        val tree = ConfigTree(root)

        // No value read yet: the Java assumed index 0 rather than failing.
        assertEquals("125", tree.chosenName("RATE"))

        tree.node("RATE")!!.value = NodeValue.IntVal(2)
        assertEquals("500", tree.chosenName("RATE"))

        // An index the tree cannot satisfy yields null rather than throwing.
        tree.node("RATE")!!.value = NodeValue.IntVal(9)
        assertNull(tree.chosen("RATE"))
    }

    @Test
    fun `nodeByCode round-trips every coded node`() {
        val tree = ConfigTree()
        for ((code, node) in tree.codedNodes) {
            assertEquals(node, tree.nodeByCode(code))
            assertEquals(code, node.code)
        }
    }

    @Test
    fun `describe renders codes and structure for the debug console`() {
        val dump = ConfigTree().describe()
        assertTrue(dump.contains("<root>"))
        assertTrue(dump.contains("ADMIN"))
        assertTrue(dump.contains("CRC32"))
        assertTrue(dump.contains("VAL_U32"))
    }
}
