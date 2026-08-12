package com.mooshim.meter.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Drives one meter's config tree over a [Transport].
 *
 * This replaces the Java's blocking design, where every operation took two process-wide static
 * ReentrantLocks and parked a thread on a condition variable until a GATT callback signalled
 * it (`PeripheralWrapper.protectedCall`, legacy-app PeripheralWrapper.java:87-130). Nothing
 * blocks here: [read] and [write] suspend, and ordering is enforced by a Mutex.
 *
 * Not thread-confined by itself — the caller is expected to give it a single-threaded scope so
 * tree mutation is serialised by construction.
 */
class MeterLink(
    private val transport: Transport,
    private val scope: CoroutineScope,
    val tree: ConfigTree = ConfigTree(),
    private val cache: TreeCache = InMemoryTreeCache(),
) {
    private val framer = PacketFramer()

    // Resolves against the live tree, so it keeps working across a tree swap. Safe because
    // PacketReassembler parses a whole packet before returning, and the swap happens while
    // handling the resulting updates.
    private val reassembler = PacketReassembler { code -> tree.nodeByCode(code)?.type }

    private val _updates = MutableSharedFlow<NodeUpdate>(extraBufferCapacity = 256)

    /** Every decoded notification, including unsolicited streaming samples. */
    val updates: SharedFlow<NodeUpdate> = _updates.asSharedFlow()

    private val writeLock = Mutex()
    private var pump: Job? = null

    /** Begins consuming the transport. Idempotent. */
    fun start() {
        if (pump != null) return
        pump = scope.launch {
            transport.inbound.collect { packet ->
                for (update in reassembler.onPacket(packet.bytes)) {
                    tree.nodeByCode(update.code)?.value = update.value
                    _updates.emit(update)
                }
            }
        }
    }

    fun stop() {
        pump?.cancel()
        pump = null
        reassembler.reset()
    }

    /** Values arriving for one node, e.g. the sample stream on CH1:VALUE. */
    fun valuesOf(path: String): Flow<NodeValue> {
        val code = tree.node(path)?.code ?: ConfigNode.NO_CODE
        return updates.filter { it.code == code }.map { it.value }
    }

    /**
     * Requests a node's value and waits for the reply.
     *
     * Returns null on timeout or if the path does not exist. The 2 s budget is the Java's
     * (`ConfigTree.java:250`).
     *
     * Note this cannot distinguish the reply from an unsolicited streaming update on the same
     * node — neither could the Java, which signalled a condition on any notification for the
     * node. For a streaming node any fresh value is a correct answer anyway.
     */
    suspend fun read(path: String, timeout: Duration = DEFAULT_TIMEOUT): NodeValue? {
        val node = tree.node(path)
        if (node == null) {
            MeterLog.current.e(TAG, "No such node: $path")
            return null
        }
        if (node.code == ConfigNode.NO_CODE) {
            MeterLog.current.e(TAG, "Node $path has no short code and cannot be read")
            return null
        }
        return request(node.code, ValueCodec.encodeRead(node.code), timeout)
    }

    /**
     * Writes a node's value.
     *
     * With [awaitEcho] the call suspends until the meter reports the node's new value, which is
     * how the Java's blocking `sendValue` behaved. Without it the local value is updated
     * optimistically and the call returns immediately (`ConfigTree.java:269-272`).
     */
    suspend fun write(
        path: String,
        value: NodeValue,
        awaitEcho: Boolean = true,
        timeout: Duration = DEFAULT_TIMEOUT,
    ): NodeValue? {
        val node = tree.node(path)
        if (node == null) {
            MeterLog.current.e(TAG, "No such node: $path")
            return null
        }
        if (node.code == ConfigNode.NO_CODE) {
            MeterLog.current.e(TAG, "Node $path has no short code and cannot be written")
            return null
        }

        val payload = ValueCodec.encodeWrite(node.code, node.type, value)
        if (!awaitEcho) {
            node.value = value
            writeLock.withLock { transport.write(framer.frame(payload)) }
            return value
        }
        return request(node.code, payload, timeout)
    }

    /**
     * Sends a request and waits for a notification on [code].
     *
     * The collector is started UNDISPATCHED so it is subscribed before the request goes out.
     * Without that the reply can land between the write and the subscription and be missed —
     * the race the Java avoided by holding its condition lock across both steps.
     */
    private suspend fun request(code: Int, payload: ByteArray, timeout: Duration): NodeValue? =
        withTimeoutOrNull(timeout) {
            coroutineScope {
                val reply = async(start = CoroutineStart.UNDISPATCHED) {
                    updates.first { it.code == code }.value
                }
                writeLock.withLock { transport.write(framer.frame(payload)) }
                reply.await()
            }
        } ?: run {
            MeterLog.current.w(TAG, "Timed out waiting for code $code")
            null
        }

    /**
     * The Java's string command interface, kept for the debug protocol console.
     *
     * `"CH1:RANGE_I 2"` writes, `"CH1:RANGE_I"` reads. Path is upper-cased and the split is on
     * the first space only (`ConfigTree.java:673-695`).
     */
    suspend fun command(commandLine: String): NodeValue? {
        val parts = commandLine.trim().split(' ', limit = 2)
        val path = parts[0].uppercase()
        val node = tree.node(path) ?: run {
            MeterLog.current.e(TAG, "No such node: $path")
            return null
        }
        if (parts.size == 1) return read(path)

        val parsed = parseValue(node.type, parts[1]) ?: run {
            MeterLog.current.e(TAG, "Cannot parse '${parts[1]}' as ${node.type}")
            return null
        }
        return write(path, parsed)
    }

    /**
     * Performs the tree handshake and leaves [tree] holding the meter's real config tree.
     *
     * 1. read ADMIN:CRC32
     * 2. if that CRC is cached, use the stored blob; otherwise download ADMIN:TREE
     * 3. write the CRC back so the meter knows we are in sync
     *
     * Ported from `ConfigTree.attach` (legacy-app ConfigTree.java:456-486).
     */
    suspend fun attachTree(): TreeAttachResult {
        val reportedCrc = read(ADMIN_CRC32)?.asInt
            ?: return TreeAttachResult.Failed("Meter did not report its tree CRC")

        val cached = cache.get(reportedCrc)
        val blob: ByteArray
        val source: TreeSource

        if (cached != null) {
            blob = cached
            source = TreeSource.CACHE
        } else {
            val downloaded = read(ADMIN_TREE, timeout = TREE_TIMEOUT)?.asBytes
                ?: return TreeAttachResult.Failed("Meter did not send its config tree")
            blob = downloaded
            source = TreeSource.DOWNLOAD
        }

        val computedCrc = TreeCodec.crc32(blob)
        if (source == TreeSource.CACHE && computedCrc != reportedCrc) {
            // Should be impossible, since the cache is keyed on the CRC. Refuse it rather than
            // driving the meter with a tree that does not match its firmware.
            return TreeAttachResult.Failed(
                "Cached tree CRC ${Integer.toHexString(computedCrc)} does not match the meter's " +
                    Integer.toHexString(reportedCrc),
            )
        }

        val root = try {
            TreeCodec.decodeTree(blob)
        } catch (e: ConfigTreeException) {
            return TreeAttachResult.Failed(e.message ?: "Could not decode the config tree")
        }

        tree.replaceRoot(root)
        tree.node(ADMIN_CRC32)?.value = NodeValue.IntVal(computedCrc)
        cache.put(computedCrc, blob)

        // Confirm to the meter. Fire and forget: the Java did not check this either, and a
        // failure here costs a redundant tree download next time, nothing more.
        write(ADMIN_CRC32, NodeValue.IntVal(computedCrc), awaitEcho = false)

        MeterLog.current.d(
            TAG,
            "Tree attached from $source, crc=${Integer.toHexString(computedCrc)}, " +
                "${tree.codedNodes.size} addressable nodes",
        )
        return TreeAttachResult.Success(computedCrc, tree.codedNodes.size, source)
    }

    /**
     * Reads the nodes the meter screen needs, in a fixed order.
     *
     * Deliberately not the Java's `refreshAll()`, which walked every short code issuing a
     * blocking read (`ConfigTree.java:697-707`). On newer firmware that sweep would touch
     * LOG:POLLDIR and LOG:STREAM:*, where a read has side effects. Disassembling the shipping
     * v1.0.55 confirms the vendor reached the same conclusion: `ConfigTree.refreshAll` is still
     * present in that build but has no call site anywhere.
     *
     * Missing nodes are skipped, so this is safe across firmware revisions.
     */
    suspend fun readInitialState(paths: List<String> = INITIAL_READS): Map<String, NodeValue> {
        val out = LinkedHashMap<String, NodeValue>()
        for (path in paths) {
            if (tree.node(path) == null) {
                MeterLog.current.d(TAG, "Skipping $path; not present in this firmware")
                continue
            }
            read(path)?.let { out[path] = it }
        }
        return out
    }

    companion object {
        private const val TAG = "MeterLink"

        val DEFAULT_TIMEOUT: Duration = 2.seconds

        /** The tree is several kB delivered 19 bytes at a time, so it needs longer. */
        val TREE_TIMEOUT: Duration = 15.seconds

        const val ADMIN_CRC32 = "ADMIN:CRC32"
        const val ADMIN_TREE = "ADMIN:TREE"

        /** Corroborated against the v1.0.55 string pool. */
        val INITIAL_READS = listOf(
            "PCB_VERSION", "NAME", "BAT_V",
            "SAMPLING:RATE", "SAMPLING:DEPTH", "SAMPLING:TRIGGER",
            // LOG:STATUS is not in the v1.0.55 sequence but the meter screen needs it to
            // disable the log button and show why. It is a plain status read with no side
            // effects, unlike LOG:POLLDIR and LOG:STREAM:*, which this list deliberately omits.
            "LOG:ON", "LOG:INTERVAL", "LOG:STATUS",
            "CH1:MAPPING", "CH1:RANGE_I", "CH1:VALUE", "CH1:OFFSET", "CH1:ANALYSIS",
            "CH2:MAPPING", "CH2:RANGE_I", "CH2:VALUE", "CH2:OFFSET", "CH2:ANALYSIS",
            "SHARED",
        )

        /** Parses a value from the string form the console and the Java's command API use. */
        fun parseValue(type: NodeType, text: String): NodeValue? = try {
            when (type) {
                NodeType.CHOOSER, NodeType.VAL_U8, NodeType.VAL_S8,
                NodeType.VAL_U16, NodeType.VAL_S16,
                NodeType.VAL_U32, NodeType.VAL_S32,
                -> NodeValue.IntVal(text.trim().toInt())

                NodeType.VAL_FLT -> NodeValue.FloatVal(text.trim().toFloat())
                NodeType.VAL_STR -> NodeValue.StringVal(text)
                NodeType.PLAIN, NodeType.LINK, NodeType.VAL_BIN -> null
            }
        } catch (e: NumberFormatException) {
            null
        }
    }
}

enum class TreeSource { CACHE, DOWNLOAD }

sealed interface TreeAttachResult {
    data class Success(val crc: Int, val codedNodes: Int, val source: TreeSource) : TreeAttachResult
    data class Failed(val reason: String) : TreeAttachResult
}
