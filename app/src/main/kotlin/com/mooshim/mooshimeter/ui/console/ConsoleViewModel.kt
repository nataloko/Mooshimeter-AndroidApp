package com.mooshim.mooshimeter.ui.console

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mooshim.meter.protocol.ConfigTree
import com.mooshim.meter.protocol.NodeType
import com.mooshim.meter.protocol.NodeValue
import com.mooshim.mooshimeter.device.MeterRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One addressable node, as the console shows it. */
data class NodeRow(
    val code: Int,
    val path: String,
    val type: NodeType,
    val value: String,
)

/** A question about this firmware that the console can answer on the spot. */
data class Probe(
    val question: String,
    val detail: String,
    val answer: Boolean?,
)

data class ConsoleEntry(val command: String, val reply: String)

data class ConsoleUiState(
    val connected: Boolean = false,
    val summary: String = "",
    val nodes: List<NodeRow> = emptyList(),
    val filter: String = "",
    val probes: List<Probe> = emptyList(),
    val history: List<ConsoleEntry> = emptyList(),
    /**
     * The whole tree, indented, including the PLAIN and LINK nodes the table below cannot show.
     *
     * Those nodes carry no short code, so they never appear in a code-keyed listing — and a
     * CHOOSER's children are exactly such nodes. That gap is not academic: writing to a chooser
     * means writing a child *index*, so without this there is no way to see what index means
     * what on the firmware in front of you. It is what showed the meter's REBOOT chooser names
     * its second choice SHIPMODE, not the SHIPPING the old app assumed.
     */
    val tree: String = "",
    val showTree: Boolean = false,
    val busy: Boolean = false,
    /** Notifications decoded since this screen opened, and the recent rate. */
    val notifications: Int = 0,
    val notificationsPerSecond: Float = 0f,
    /** Which nodes the meter has pushed, and how often. */
    val notifiedNodes: Map<String, Int> = emptyMap(),
)

/**
 * The debug protocol console.
 *
 * This screen exists because two questions about the rewrite can only be answered by a real
 * meter, and both are one glance away here rather than a debug build away:
 *
 *  - does the `LOG:` download subtree exist on this firmware? Everything in the SD-log plan is
 *    reverse-engineered from the shipping v1.0.55 APK, and if those nodes are absent then log
 *    *download* is undeliverable and the feature degrades to recording only.
 *  - how many addressable nodes does the tree actually have? The short-code space is 128,
 *    because 0x80 is the write flag; exceeding it is a hard failure, not a truncation.
 *
 * It also carries the Java's string command interface (`ConfigTree.command`, legacy-app
 * ConfigTree.java:673-695), which is the only way to poke at a node the UI does not expose.
 */
class ConsoleViewModel(
    address: String,
    repository: MeterRepository,
) : ViewModel() {

    private val session = repository.session(address)

    private val _state = MutableStateFlow(ConsoleUiState(connected = session != null))
    val state: StateFlow<ConsoleUiState> = _state.asStateFlow()

    init {
        refresh()
        // Values change constantly while streaming; the table follows them.
        session?.meter?.link?.let { link ->
            viewModelScope.launch {
                link.updates.collect { update ->
                    // Counting them is the quickest way to tell a meter that is streaming from
                    // one that is merely answering reads — a distinction that is otherwise
                    // invisible when the measured value happens to be steady.
                    val seen = _state.value.notifications + 1
                    val elapsed = (System.nanoTime() - openedNanos) / 1e9f
                    val path = link.tree.nodeByCode(update.code)?.path ?: "code ${update.code}"
                    _state.value = _state.value.copy(
                        notifications = seen,
                        notificationsPerSecond = if (elapsed > 0f) seen / elapsed else 0f,
                        notifiedNodes = _state.value.notifiedNodes +
                            (path to (_state.value.notifiedNodes[path] ?: 0) + 1),
                    )
                    refresh()
                }
            }
        }
    }

    private val openedNanos = System.nanoTime()

    fun setFilter(text: String) {
        _state.value = _state.value.copy(filter = text)
        refresh()
    }

    fun toggleTree() {
        _state.value = _state.value.copy(showTree = !_state.value.showTree)
        refresh()
    }

    /** Runs one command line, e.g. `CH1:RANGE_I 2` to write or `CH1:RANGE_I` to read. */
    fun run(commandLine: String) {
        val link = session?.meter?.link ?: return
        val trimmed = commandLine.trim()
        if (trimmed.isEmpty() || _state.value.busy) return

        _state.value = _state.value.copy(busy = true)
        viewModelScope.launch {
            val reply = try {
                link.command(trimmed)?.display() ?: "no reply (timed out, or no such node)"
            } catch (e: Exception) {
                "error: ${e.message}"
            }
            _state.value = _state.value.copy(
                busy = false,
                history = (_state.value.history + ConsoleEntry(trimmed, reply)).takeLast(MAX_HISTORY),
            )
            refresh()
        }
    }

    private fun refresh() {
        val tree = session?.meter?.link?.tree ?: return
        val filter = _state.value.filter.uppercase()
        val rows = tree.codedNodes.entries
            .map { (code, node) -> NodeRow(code, node.path, node.type, node.value.display()) }
            .filter { filter.isEmpty() || it.path.contains(filter) }
            .sortedBy { it.code }

        _state.value = _state.value.copy(
            summary = summarise(tree),
            nodes = rows,
            probes = probe(tree),
            // Only while it is on screen: describe() walks the whole tree, and refresh() runs
            // on every notification, which is several times a second while streaming.
            tree = if (_state.value.showTree) tree.describe() else "",
        )
    }

    private fun summarise(tree: ConfigTree): String {
        val count = tree.codedNodes.size
        val crc = tree.value("ADMIN:CRC32")?.let { (it as? NodeValue.IntVal)?.value }
        return buildString {
            append(count)
            append(" of ")
            append(SHORT_CODE_LIMIT)
            append(" addressable nodes")
            append("  ·  ")
            append(_state.value.notifications)
            append(" notifications, ")
            append("%.1f".format(_state.value.notificationsPerSecond))
            append("/s")
            val pushed = _state.value.notifiedNodes
            if (pushed.isNotEmpty()) {
                append("\n")
                append(pushed.entries.joinToString(", ") { "${it.key} x${it.value}" })
            }
            crc?.let { append("  ·  tree CRC ").append(Integer.toHexString(it)) }
        }
    }

    /**
     * The `LOG:` node names come from the v1.0.55 dex string pool, not from documentation, so
     * "present" here means "this firmware has a node by that name" — nothing more. Whether the
     * download sequencing works is a separate question this cannot answer.
     */
    private fun probe(tree: ConfigTree): List<Probe> = listOf(
        Probe(
            question = "Short-code space",
            detail = "0x80 is the write flag, so a tree cannot address more than " +
                "$SHORT_CODE_LIMIT nodes",
            answer = tree.codedNodes.size <= SHORT_CODE_LIMIT,
        ),
        Probe(
            question = "On-meter logging",
            detail = "LOG:ON, LOG:INTERVAL, LOG:STATUS",
            answer = listOf("LOG:ON", "LOG:INTERVAL", "LOG:STATUS").all { tree.node(it) != null },
        ),
        Probe(
            question = "Log directory listing",
            detail = "LOG:POLLDIR, LOG:INFO:INDEX, LOG:INFO:END_TIME, LOG:INFO:N_BYTES",
            answer = listOf(
                "LOG:POLLDIR", "LOG:INFO:INDEX", "LOG:INFO:END_TIME", "LOG:INFO:N_BYTES",
            ).all { tree.node(it) != null },
        ),
        Probe(
            question = "Log download",
            detail = "LOG:STREAM:INDEX, LOG:STREAM:OFFSET, LOG:STREAM:DATA",
            answer = listOf(
                "LOG:STREAM:INDEX", "LOG:STREAM:OFFSET", "LOG:STREAM:DATA",
            ).all { tree.node(it) != null },
        ),
        Probe(
            question = "Log deletion",
            detail = "LOG:DELETE",
            answer = tree.node("LOG:DELETE") != null,
        ),
        // LINK nodes carry no short code, so they never show up in the table below. This is the
        // only place they are visible at all, which is why the failing case names them.
        tree.pathsOf(NodeType.LINK).let { links ->
            Probe(
                question = "No LINK nodes in the tree",
                detail = if (links.isEmpty()) {
                    "The Java resolved LINK by name in one place and by value in another, so " +
                        "no LINK was ever reachable"
                } else {
                    "This firmware has ${links.size}: ${links.joinToString(", ")}"
                },
                answer = links.isEmpty(),
            )
        },
    )

    private fun ConfigTree.pathsOf(type: NodeType): List<String> {
        val out = mutableListOf<String>()
        walk { if (it.type == type) out += it.path }
        return out
    }

    private companion object {
        /** Codes run 0x00..0x7F; 0x80 is the write flag (`ConfigTree.java:189`). */
        const val SHORT_CODE_LIMIT = 128
        const val MAX_HISTORY = 50
    }
}

private fun NodeValue?.display(): String = when (this) {
    null -> "—"
    is NodeValue.IntVal -> value.toString()
    is NodeValue.FloatVal -> value.toString()
    is NodeValue.StringVal -> "\"$value\""
    is NodeValue.BytesVal -> "${value.size} bytes"
}
