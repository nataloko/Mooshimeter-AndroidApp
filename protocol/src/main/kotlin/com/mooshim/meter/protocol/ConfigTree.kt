package com.mooshim.meter.protocol

/**
 * One node of the meter's config tree.
 *
 * The tree's *shape* comes from the meter (see [TreeCodec]); short codes are never
 * transmitted, they are re-derived from tree order on both sides.
 */
class ConfigNode(
    val type: NodeType,
    val name: String,
    val children: List<ConfigNode> = emptyList(),
) {
    /** Assigned by [ConfigTree.assignShortCodes]; [NO_CODE] for PLAIN and LINK nodes. */
    var code: Int = NO_CODE
        internal set

    var parent: ConfigNode? = null
        internal set

    /** Last known value, from a notification or an optimistic local write. */
    @Volatile
    var value: NodeValue? = null

    private var cachedPath: String? = null

    /** Colon-separated path from the root, excluding the root's empty name. */
    val path: String
        get() = cachedPath ?: buildString {
            val chain = generateSequence(this@ConfigNode) { it.parent }.toList().asReversed()
            chain.filter { it.name.isNotEmpty() }.joinTo(this, separator = ":") { it.name }
        }.also { cachedPath = it }

    fun child(name: String): ConfigNode? = children.firstOrNull { it.name == name }

    /** Index of this node among its siblings — the value a parent CHOOSER holds. */
    val indexInParent: Int
        get() = parent?.children?.indexOf(this) ?: -1

    override fun toString(): String =
        if (code == NO_CODE) name else "$code:$name"

    companion object {
        const val NO_CODE = -1
    }
}

/**
 * The meter's config tree: a node graph plus the short-code table used to address it.
 *
 * Ported from legacy-app ConfigTree.java. The stateful parts (blocking reads, notification
 * handlers, the GATT link) live in [MeterLink] instead; this class is pure structure so it
 * can be tested without coroutines or Android.
 */
class ConfigTree(root: ConfigNode = bootstrapRoot()) {

    var root: ConfigNode = root
        private set

    private var codes: Map<Int, ConfigNode> = emptyMap()

    init {
        assignShortCodes()
    }

    /** Every node with a short code, keyed by that code. */
    val codedNodes: Map<Int, ConfigNode> get() = codes

    /** Replaces the whole node graph, e.g. after downloading ADMIN:TREE. */
    fun replaceRoot(newRoot: ConfigNode) {
        root = newRoot
        assignShortCodes()
    }

    /**
     * Walks depth-first, pre-order (self before children), assigning consecutive codes from 0
     * to every node that needs one. `ConfigTree.java:592-621`.
     *
     * Order is the entire contract here: the meter derives the same numbering from the same
     * tree, and nothing about the mapping travels over the wire.
     */
    fun assignShortCodes() {
        val table = LinkedHashMap<Int, ConfigNode>()
        var next = 0

        fun visit(node: ConfigNode, parent: ConfigNode?) {
            node.parent = parent
            if (node.type.needsShortCode) {
                node.code = next++
                table[node.code] = node
            } else {
                node.code = ConfigNode.NO_CODE
            }
            node.children.forEach { visit(it, node) }
        }
        visit(root, null)

        if (table.size > ValueCodec.MAX_CODED_NODES) {
            // Not recoverable: codes past 0x7F collide with the write flag, so those nodes
            // are unaddressable and every notification carrying one would desync the parser.
            throw ConfigTreeException(
                "Tree has ${table.size} addressable nodes but the protocol allows at most " +
                    "${ValueCodec.MAX_CODED_NODES} (0x80 is the write flag). This firmware " +
                    "cannot be driven by this protocol.",
            )
        }
        codes = table
        MeterLog.current.d(TAG, "Assigned ${table.size} short codes")
    }

    fun node(path: String): ConfigNode? {
        if (path.isEmpty()) return root
        var current: ConfigNode = root
        for (segment in path.split(':')) {
            current = current.child(segment) ?: return null
        }
        return current
    }

    fun nodeByCode(code: Int): ConfigNode? = codes[code]

    fun value(path: String): NodeValue? = node(path)?.value

    /**
     * Resolves a CHOOSER to the child it currently selects, following LINK indirection.
     *
     * The Java had two disagreeing implementations: `ConfigNode.getChosen()` resolved a LINK
     * by its *name* (ConfigTree.java:132-138) while `getInputNode()` resolved it by its
     * *value* (MooshimeterDevice.java:138-148) — and since value starts as an Integer, that
     * second path would have thrown ClassCastException. Resolving by name, as the working one
     * did.
     */
    fun chosen(path: String): ConfigNode? {
        val chooser = node(path) ?: return null
        val index = chooser.value?.asInt ?: 0
        return resolve(chooser.children.getOrNull(index) ?: return null)
    }

    /**
     * Follows LINK indirection to the node actually referred to.
     *
     * A LINK's *own short name* is the path of its target, read from the root — so
     * `CH1:MAPPING:SHARED` points at the top-level `SHARED` node. Real firmware does use these:
     * a 2018 meter (PCB 8) has exactly two, `CH1:MAPPING:SHARED` and `CH2:MAPPING:SHARED`,
     * which is how both channels reach the one set of aux-voltage, resistance and diode inputs.
     * An earlier reading of the Java concluded no LINK was reachable; hardware says otherwise.
     */
    fun resolve(node: ConfigNode): ConfigNode? {
        var current: ConfigNode? = node
        var hops = 0
        while (current != null && current.type == NodeType.LINK) {
            if (hops++ >= MAX_LINK_HOPS) {
                MeterLog.current.e(TAG, "LINK cycle at ${node.path}, giving up")
                return null
            }
            current = node(current.name)
        }
        return current
    }

    fun chosenName(path: String): String? = chosen(path)?.name

    /**
     * Follows choosers and links from [path] until neither applies, giving the node actually
     * selected — e.g. `CH1:MAPPING` on real firmware resolves through the shared link and the
     * shared chooser to `SHARED:RESISTANCE`.
     *
     * One step of [chosen] is not enough: a link can land on another chooser, which is exactly
     * the shape real firmware uses. Ported from `MooshimeterDevice.getInputNode`
     * (legacy-app MooshimeterDevice.java:138-148).
     */
    fun selected(path: String): ConfigNode? {
        var current = node(path) ?: return null
        repeat(MAX_LINK_HOPS) {
            current = when (current.type) {
                NodeType.LINK -> resolve(current) ?: return null
                NodeType.CHOOSER ->
                    current.children.getOrNull(current.value?.asInt ?: 0) ?: return null
                else -> return current
            }
        }
        MeterLog.current.e(TAG, "Gave up resolving $path; the tree links in a circle")
        return null
    }

    fun selectedName(path: String): String? = selected(path)?.name

    /** Depth-first pre-order walk, same order as short-code assignment. */
    fun walk(action: (ConfigNode) -> Unit) {
        fun visit(n: ConfigNode) {
            action(n)
            n.children.forEach(::visit)
        }
        visit(root)
    }

    /** Human-readable dump for the debug protocol console. */
    fun describe(): String = buildString {
        walk { node ->
            val depth = generateSequence(node) { it.parent }.count() - 1
            append("  ".repeat(depth))
            append(if (node.code == ConfigNode.NO_CODE) "    " else node.code.toString().padStart(3) + " ")
            append(node.name.ifEmpty { "<root>" })
            append("  [").append(node.type).append(']')
            node.value?.let { append("  = ").append(it) }
            append('\n')
        }
    }

    companion object {
        private const val TAG = "ConfigTree"

        /** A tree is not deep enough for legitimate chains; more than this means a cycle. */
        private const val MAX_LINK_HOPS = 8

        /**
         * The minimal tree every firmware guarantees, used before the real one is downloaded.
         * Codes come out as CRC32=0, TREE=1, DIAGNOSTIC=2. `ConfigTree.java:506-514`.
         */
        fun bootstrapRoot(): ConfigNode = ConfigNode(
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
            ),
        )
    }
}

class ConfigTreeException(message: String, cause: Throwable? = null) : Exception(message, cause)
