package com.mooshim.meter.sim

import com.mooshim.meter.protocol.ConfigNode
import com.mooshim.meter.protocol.ConfigTree
import com.mooshim.meter.protocol.MeterLog
import com.mooshim.meter.protocol.NodeType
import com.mooshim.meter.protocol.NodeValue
import com.mooshim.meter.protocol.PacketFramer
import com.mooshim.meter.protocol.PacketReassembler
import com.mooshim.meter.protocol.TimedBytes
import com.mooshim.meter.protocol.Transport
import com.mooshim.meter.protocol.TreeCodec
import com.mooshim.meter.protocol.ValueCodec
import com.mooshim.meter.protocol.asInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * A meter that exists only in memory, speaking the real wire protocol.
 *
 * The seam is deliberately this low. Because the simulator is a [Transport] rather than a fake
 * device object, everything above it — framing, reassembly, the value codec, ConfigTree, the
 * reading formatter, autoranging — is the same code that talks to real hardware. A bug found
 * against the simulator is a real bug.
 *
 * The vendor's own v1.0.55 took the shallower route: its `SimulatedMooshimeterDevice`
 * implements the whole control interface directly, duplicating precisely the logic most worth
 * exercising.
 */
class FakeMeterTransport(
    private val scope: CoroutineScope,
    root: ConfigNode = SimulatedTree.root(),
    private val seed: Int = 1,
    /** Notification latency, so the UI sees realistic timing rather than instant replies. */
    private val replyDelayMillis: Long = 8,
) : Transport {

    /** The simulator's own view of the tree — the phone starts out knowing only the bootstrap. */
    private val tree = ConfigTree(root)

    private val treeBlob: ByteArray = TreeCodec.deflate(TreeCodec.encodeNodes(root))
    private val treeCrc: Int = TreeCodec.crc32(treeBlob)

    private val outbound = MutableSharedFlow<TimedBytes>(extraBufferCapacity = 512)
    override val inbound: Flow<TimedBytes> = outbound.asSharedFlow()

    private val framer = PacketFramer()
    private val sendLock = Mutex()
    private val random = Random(seed)

    private var streamJob: Job? = null
    private var elapsedSeconds = 0.0

    /** Set by the harness so a test can watch what the phone asked for. */
    val requestLog = mutableListOf<String>()

    init {
        seedValues()
    }

    // ---- Transport ----

    override suspend fun write(packet: ByteArray) {
        // The phone's packets are [seq][opcode][value...]. No reassembly is needed in this
        // direction: the protocol has no multi-packet write, since a payload over 19 bytes is
        // rejected outright. So each packet is a complete request.
        if (packet.size < 2) return
        val body = packet.copyOfRange(1, packet.size)
        val opcode = body[0].toInt() and 0xFF

        val isWrite = opcode and ValueCodec.WRITE_FLAG != 0
        val code = opcode and ValueCodec.MAX_SHORT_CODE
        val node = tree.nodeByCode(code) ?: run {
            MeterLog.current.w(TAG, "Phone addressed unknown code $code")
            return
        }

        if (!isWrite) {
            requestLog += "READ ${node.path}"
            respond(node)
            return
        }

        val buf = ValueCodec.buffer(body).also { it.position(1) }
        val decoded = ValueCodec.decode(node.type, buf) ?: run {
            MeterLog.current.w(TAG, "Could not decode a write to ${node.path}")
            return
        }
        requestLog += "WRITE ${node.path} = $decoded"
        applyWrite(node, decoded)
        respond(node)
    }

    // ---- Behaviour ----

    private fun applyWrite(node: ConfigNode, value: NodeValue) {
        node.value = value
        when (node.path) {
            "SAMPLING:TRIGGER" -> when (value.asInt) {
                TRIGGER_OFF -> stopStreaming()
                TRIGGER_SINGLE -> scope.launch { emitSamples() }
                TRIGGER_CONTINUOUS -> startStreaming()
            }
            // Changing input or range resets the value so the UI cannot show a stale reading
            // from the previous configuration.
            "CH1:MAPPING", "CH1:RANGE_I" -> refreshChannel("CH1")
            "CH2:MAPPING", "CH2:RANGE_I" -> refreshChannel("CH2")
        }
    }

    private fun refreshChannel(channel: String) {
        tree.node("$channel:VALUE")?.value = NodeValue.FloatVal(simulate(channel))
    }

    private suspend fun respond(node: ConfigNode) {
        if (replyDelayMillis > 0) delay(replyDelayMillis)
        when (node.path) {
            "ADMIN:CRC32" -> notify(node, NodeValue.IntVal(treeCrc))
            "ADMIN:TREE" -> notify(node, NodeValue.BytesVal(treeBlob))
            else -> notify(node, node.value ?: defaultFor(node.type))
        }
    }

    /**
     * Emits a notification, chunked into 19-byte payloads.
     *
     * The tree blob is several kB, so this is the path that exercises multi-packet reassembly
     * end to end — the same path a log download will take.
     */
    private suspend fun notify(node: ConfigNode, value: NodeValue) {
        if (node.code == ConfigNode.NO_CODE) return
        val body = ValueCodec.encodeNotification(node.code, node.type, value)
        sendLock.withLock {
            var offset = 0
            while (offset < body.size) {
                val length = minOf(ValueCodec.MAX_PAYLOAD, body.size - offset)
                val chunk = body.copyOfRange(offset, offset + length)
                outbound.emit(TimedBytes(elapsedNanos(), framer.frame(chunk)))
                offset += length
            }
        }
    }

    // ---- Streaming ----

    private fun startStreaming() {
        if (streamJob?.isActive == true) return
        streamJob = scope.launch {
            while (isActive) {
                emitSamples()
                delay(SAMPLE_PERIOD_MILLIS)
            }
        }
    }

    private fun stopStreaming() {
        streamJob?.cancel()
        streamJob = null
    }

    private suspend fun emitSamples() {
        elapsedSeconds += SAMPLE_PERIOD_MILLIS / 1000.0

        for (channel in listOf("CH1", "CH2")) {
            val reading = simulate(channel)
            tree.node("$channel:VALUE")?.let { node ->
                node.value = NodeValue.FloatVal(reading)
                notify(node, node.value!!)
            }
        }

        val power = (tree.node("CH1:VALUE")?.value as? NodeValue.FloatVal)?.value ?: 0f
        val volts = (tree.node("CH2:VALUE")?.value as? NodeValue.FloatVal)?.value ?: 0f
        tree.node("REAL_PWR")?.let { node ->
            node.value = NodeValue.FloatVal(power * volts * POWER_FACTOR)
            notify(node, node.value!!)
        }

        // Battery sags slowly so the gauge visibly moves over a long session.
        tree.node("BAT_V")?.let { node ->
            val volts0 = (BATTERY_START - elapsedSeconds * BATTERY_DROOP_PER_SECOND)
                .coerceAtLeast(BATTERY_FLOOR.toDouble())
            node.value = NodeValue.FloatVal(volts0.toFloat())
        }
    }

    /**
     * A plausible signal for whatever the channel is currently measuring.
     *
     * Values sit inside the selected range so autoranging settles rather than oscillating,
     * with enough noise and drift that the graph and the spoken-readout thresholds have
     * something to react to.
     */
    private fun simulate(channel: String): Float {
        val inputName = tree.chosen("$channel:MAPPING")?.name ?: return 0f
        val noise = (random.nextFloat() - 0.5f) * 2f
        val phase = sin(2 * PI * elapsedSeconds / WAVE_PERIOD_SECONDS).toFloat()

        return when (inputName) {
            "CURRENT" -> 0.12f + 0.02f * phase + 0.002f * noise
            "VOLTAGE" -> 1.48f + 0.05f * phase + 0.004f * noise
            "TEMP" -> 295.5f + 0.4f * phase + 0.05f * noise
            "AUX_V" -> 0.42f + 0.03f * phase + 0.003f * noise
            "RESISTANCE" -> if (probesShorted) 0.4f + 0.05f * noise else 986f + 4f * phase + 1.5f * noise
            // Below the 100 mV continuity threshold while shorted, a silicon junction drop
            // otherwise. See [probesShorted].
            "DIODE" -> if (probesShorted) 0.002f + 0.0005f * noise else 0.61f + 0.004f * phase + 0.001f * noise
            else -> 0f
        }
    }

    /**
     * Whether the simulated probes are touching, cycling on a fixed schedule.
     *
     * The continuity buzzer is the one feature that cannot be exercised by a signal that merely
     * drifts: it needs the reading to cross 100 mV in both directions, so that the tone's
     * lead-in, its refill loop and its lead-out all run. Shorting real probes is the hardware
     * test; this is how the same path is reachable without them.
     */
    val probesShorted: Boolean
        get() = (elapsedSeconds % CONTINUITY_CYCLE_SECONDS) < CONTINUITY_SHORT_SECONDS

    // ---- Setup ----

    private fun seedValues() {
        fun set(path: String, value: NodeValue) {
            tree.node(path)?.value = value
        }
        set("ADMIN:CRC32", NodeValue.IntVal(treeCrc))
        set("PCB_VERSION", NodeValue.IntVal(8))
        set("NAME", NodeValue.StringVal("Simulated"))
        set("TIME_UTC", NodeValue.IntVal(0))
        set("BAT_V", NodeValue.FloatVal(BATTERY_START.toFloat()))
        set("REAL_PWR", NodeValue.FloatVal(0f))
        set("SAMPLING:RATE", NodeValue.IntVal(0)) // 125 Hz
        set("SAMPLING:DEPTH", NodeValue.IntVal(1)) // 64 samples
        set("SAMPLING:TRIGGER", NodeValue.IntVal(TRIGGER_OFF))
        set("LOG:ON", NodeValue.IntVal(0))
        set("LOG:INTERVAL", NodeValue.IntVal(1))
        set("LOG:STATUS", NodeValue.IntVal(LOG_STATUS_NO_MEDIA))

        for (channel in listOf("CH1", "CH2")) {
            set("$channel:MAPPING", NodeValue.IntVal(0))
            set("$channel:RANGE_I", NodeValue.IntVal(0))
            set("$channel:ANALYSIS", NodeValue.IntVal(0))
            set("$channel:OFFSET", NodeValue.FloatVal(0f))
            set("$channel:BUF_BPS", NodeValue.IntVal(24))
            set("$channel:BUF_LSB2NATIVE", NodeValue.FloatVal(1e-6f))
            refreshChannel(channel)
        }
        set("SHARED", NodeValue.IntVal(0))
    }

    private fun defaultFor(type: NodeType): NodeValue = when (type) {
        NodeType.VAL_FLT -> NodeValue.FloatVal(0f)
        NodeType.VAL_STR -> NodeValue.StringVal("")
        NodeType.VAL_BIN -> NodeValue.BytesVal(ByteArray(0))
        else -> NodeValue.IntVal(0)
    }

    private fun elapsedNanos(): Long = (elapsedSeconds * 1_000_000_000L).toLong()

    fun shutdown() {
        stopStreaming()
    }

    /** Test/diagnostic access to what the simulator currently believes. */
    fun snapshot(path: String): NodeValue? = tree.node(path)?.value

    val crc: Int get() = treeCrc
    val blobSize: Int get() = treeBlob.size

    private companion object {
        const val TAG = "FakeMeterTransport"

        const val TRIGGER_OFF = 0
        const val TRIGGER_SINGLE = 1
        const val TRIGGER_CONTINUOUS = 2

        /** LOG:STATUS index for "no SD card", from MooshimeterDevice.java:781-788. */
        const val LOG_STATUS_NO_MEDIA = 1

        const val SAMPLE_PERIOD_MILLIS = 100L
        const val WAVE_PERIOD_SECONDS = 12.0

        /** Probes shorted for the first 3 s of every 8 s. */
        const val CONTINUITY_CYCLE_SECONDS = 8.0
        const val CONTINUITY_SHORT_SECONDS = 3.0
        const val POWER_FACTOR = 0.92f

        const val BATTERY_START = 2.95
        const val BATTERY_DROOP_PER_SECOND = 0.0002
        const val BATTERY_FLOOR = 2.0f
    }
}
