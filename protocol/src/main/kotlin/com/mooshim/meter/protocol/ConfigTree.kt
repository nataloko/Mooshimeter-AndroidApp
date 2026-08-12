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
     * by its *name* (ConfigTree.java:132-138) while `getChosenNode()` resolved it by its
     * *value* (:641-655) — and since value starts as an Integer, that path would have thrown
     * ClassCastException. So no LINK is reachable on any real tree. Resolving by name here,
     * with a warning if one is ever traversed, so it surfaces instead of crashing.
     */
    fun chosen(path: String): ConfigNode? {
        val chooser = node(path) ?: return null
        val index = chooser.value?.asInt ?: 0
        val picked = chooser.children.getOrNull(index) ?: return null
        if (picked.type != NodeType.LINK) return picked

        MeterLog.current.w(TAG, "Traversed a LINK node at ${picked.path} -> ${picked.name}")
        return node(picked.name)
    }

    fun chosenName(path: String): String? = chosen(path)?.name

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
