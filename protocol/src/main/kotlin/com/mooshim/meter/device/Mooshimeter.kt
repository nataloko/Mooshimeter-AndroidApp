package com.mooshim.meter.device

import com.mooshim.meter.model.Autorange
import com.mooshim.meter.model.MeterReading
import com.mooshim.meter.model.TemperatureUnits
import com.mooshim.meter.model.Thermocouple
import com.mooshim.meter.protocol.MeterLink
import com.mooshim.meter.protocol.ConfigNode
import com.mooshim.meter.protocol.MeterLog
import com.mooshim.meter.protocol.NodeType
import com.mooshim.meter.protocol.NodeValue
import com.mooshim.meter.protocol.TreeAttachResult
import com.mooshim.meter.protocol.asFloat
import com.mooshim.meter.protocol.asInt
import com.mooshim.meter.protocol.asString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Everything the UI needs about one meter, in one snapshot. */
data class MeterState(
    val name: String = "",
    val pcbVersion: Int = 0,
    val batteryVolts: Float = 0f,
    val readings: Map<Channel, MeterReading> = emptyMap(),
    val inputs: Map<Channel, List<InputDescriptor>> = emptyMap(),
    val selectedInput: Map<Channel, Int> = emptyMap(),
    val ranges: Map<Channel, List<RangeDescriptor>> = emptyMap(),
    val selectedRange: Map<Channel, Int> = emptyMap(),
    val offsets: Map<Channel, Float> = emptyMap(),
    val sampleRates: List<String> = emptyList(),
    val sampleRateIndex: Int = 0,
    val bufferDepths: List<String> = emptyList(),
    val bufferDepthIndex: Int = 0,
    val mathMode: MathMode = MathMode.REAL_POWER,
    val streaming: Boolean = false,
    val loggingOn: Boolean = false,
    val loggingStatus: Int = 0,
    /** Seconds between logged samples, as the meter stores it. */
    val loggingIntervalSeconds: Int = 1,
) {
    /** Battery state of charge, 0..1. `(volts - 2.0) * 100`, clamped. */
    val batteryFraction: Float get() = ((batteryVolts - 2.0f) * 100f / 100f).coerceIn(0f, 1f)

    fun reading(channel: Channel): MeterReading = readings[channel] ?: MeterReading(0f)
}

/**
 * Preference-driven behaviour the device layer needs, supplied by the app so :protocol stays
 * free of DataStore.
 */
data class MeterPreferences(
    val useFahrenheit: Boolean = false,
    val autoRange: Map<Channel, Boolean> = mapOf(Channel.CH1 to true, Channel.CH2 to true),
    val autoRate: Boolean = true,
    val autoDepth: Boolean = true,
)

/**
 * A connected Mooshimeter, driven through [MeterLink].
 *
 * Ported from `MooshimeterDevice` (legacy-app devices/MooshimeterDevice.java), minus the
 * blocking-thread machinery and the legacy-firmware branch.
 */
class Mooshimeter(
    val link: MeterLink,
    private val scope: CoroutineScope,
    private val preferences: () -> MeterPreferences = { MeterPreferences() },
) {
    private val _state = MutableStateFlow(MeterState())
    val state: StateFlow<MeterState> = _state.asStateFlow()

    /**
     * Raw per-channel values as they arrive, for the graph, which must not miss samples.
     *
     * A SharedFlow rather than a StateFlow: a StateFlow conflates, so a collector that fell even
     * slightly behind would silently lose points and the trace would develop gaps it gave no
     * sign of. The buffer absorbs a slow frame; DROP_OLDEST means a genuinely stuck collector
     * loses the stalest data rather than blocking the meter's read loop.
     */
    private val _samples = MutableSharedFlow<Pair<Channel, MeterReading>>(
        extraBufferCapacity = SAMPLE_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val samples: SharedFlow<Pair<Channel, MeterReading>> = _samples.asSharedFlow()

    private var lastAutorangeAt = 0L

    /** Connects the tree, reads initial state, and starts following the sample stream. */
    suspend fun initialize(): TreeAttachResult {
        val attach = link.attachTree()
        if (attach is TreeAttachResult.Failed) return attach

        link.readInitialState()
        rebuildDescriptors()
        refreshState()
        observeUpdates()
        startHeartbeat()
        return attach
    }

    /**
     * Keeps the meter from hanging up on us.
     *
     * The Mooshimeter must hear from the phone every 20 seconds or it decides the phone has
     * fallen into a phantom connection and drops the link itself. Reading a harmless node is
     * enough; the Java read `PCB_VERSION` every 10 s from 1 s after connect
     * (MooshimeterDevice.java:535-552) and this does the same.
     *
     * Not optional, and not visible in any test against the simulator: without it a real meter
     * disconnects after roughly half a minute, which is exactly what it did on first contact.
     */
    private fun startHeartbeat() {
        scope.launch {
            delay(HEARTBEAT_FIRST_DELAY_MILLIS)
            while (isActive) {
                link.read(PCB_VERSION)
                delay(HEARTBEAT_PERIOD_MILLIS)
            }
        }
    }

    private fun observeUpdates() {
        scope.launch {
            link.updates.collect { update ->
                val node = link.tree.nodeByCode(update.code) ?: return@collect
                when (node.path) {
                    "CH1:VALUE" -> onSample(Channel.CH1)
                    "CH2:VALUE" -> onSample(Channel.CH2)
                    "BAT_V", "NAME", "LOG:ON", "LOG:STATUS", "LOG:INTERVAL" -> refreshState()
                    else -> Unit
                }
            }
        }
    }

    private suspend fun onSample(channel: Channel) {
        val reading = readingFor(channel)
        _samples.emit(channel to reading)
        _state.value = _state.value.copy(
            readings = _state.value.readings + (channel to reading) + (Channel.MATH to mathReading()),
        )
        // Autoranging runs from the CH2 stream behind a cooldown, as the Java did
        // (DeviceActivity.java:579-589) — every sample would be far too chatty.
        if (channel == Channel.CH2) maybeAutorange()
    }

    // ---- Readings ----

    /** Converts a raw node value into a displayable reading, applying units and digits. */
    fun readingFor(channel: Channel): MeterReading {
        if (channel == Channel.MATH) return mathReading()

        val input = selectedInput(channel) ?: return MeterReading(0f)
        val raw = link.tree.value("${channel.name}:VALUE")?.asFloat ?: 0f
        val offset = link.tree.value("${channel.name}:OFFSET")?.asFloat ?: 0f
        val max = rangeMax(channel)
        val enob = currentEnob(channel, input)
        val digits = MeterReading.digitsForEnob(enob)

        if (!input.isTemperature) {
            return MeterReading(raw - offset, digits, max, input.units)
        }

        // Kelvin is converted for display. Absolute for the value, relative for the range —
        // using the absolute conversion on a span would shift it by 273.15.
        val fahrenheit = preferences().useFahrenheit
        return MeterReading(
            TemperatureUnits.convertAbsolute(raw - offset, fahrenheit),
            digits,
            TemperatureUnits.convertRelative(max, fahrenheit),
            TemperatureUnits.label(fahrenheit),
        )
    }

    /**
     * The math channel.
     *
     * When the inputs cannot support the selected mode the result carries a zero max, which
     * makes MeterReading render the units alone — that is the "INVALID INPUTS" placeholder.
     */
    private fun mathReading(): MeterReading {
        val mode = _state.value.mathMode
        val ch1 = readingFor(Channel.CH1)
        val ch2 = readingFor(Channel.CH2)
        if (!mathInputsValid(mode, ch1.units, ch2.units)) {
            return MeterReading(0f, 0, 0f, INVALID_INPUTS)
        }

        return when (mode) {
            MathMode.REAL_POWER -> {
                val watts = link.tree.value("REAL_PWR")?.asFloat ?: 0f
                val shape = MeterReading.multiply(ch1, ch2)
                MeterReading(watts, shape.digits, shape.max, "W")
            }

            MathMode.APPARENT_POWER -> MeterReading.multiply(ch1, ch2)

            MathMode.POWER_FACTOR -> {
                val apparent = MeterReading.multiply(ch1, ch2)
                val real = link.tree.value("REAL_PWR")?.asFloat ?: 0f
                val pf = if (apparent.value != 0f) real / apparent.value else 0f
                MeterReading(pf, apparent.digits, apparent.max, "")
            }

            MathMode.THERMOCOUPLE_K -> {
                // CH1 reads the thermocouple voltage, CH2 the cold junction.
                val fahrenheit = preferences().useFahrenheit
                val junctionKelvin = link.tree.value("CH2:VALUE")?.asFloat ?: 0f
                val degC = Thermocouple.K.voltsToDegC(ch1.value.toDouble()).toFloat() +
                    TemperatureUnits.absKelvinToCelsius(junctionKelvin)
                val display = if (fahrenheit) TemperatureUnits.absCelsiusToFahrenheit(degC) else degC
                MeterReading(display, 4, if (fahrenheit) 1000f else 500f, TemperatureUnits.label(fahrenheit))
            }
        }
    }

    /** Ported from each MathInputDescriptor's meterSettingsAreValid (MooshimeterDevice.java:303-400). */
    private fun mathInputsValid(mode: MathMode, ch1Units: String, ch2Units: String): Boolean =
        when (mode) {
            MathMode.REAL_POWER, MathMode.APPARENT_POWER -> ch1Units == "A" && ch2Units == "V"
            MathMode.POWER_FACTOR -> (ch1Units == "A" || ch1Units == "V") && ch2Units == "V"
            MathMode.THERMOCOUPLE_K -> ch1Units == "V" && (ch2Units == "C" || ch2Units == "F")
        }

    // ---- Configuration ----

    suspend fun setInput(channel: Channel, index: Int) {
        val input = _state.value.inputs[channel]?.getOrNull(index) ?: return
        // Shared inputs first: point the shared chooser at the right input *before* aiming the
        // channel at it, so the meter is never briefly measuring the previous shared selection.
        if (input.sharedPath != null && input.sharedIndex != null) {
            link.write(input.sharedPath, NodeValue.IntVal(input.sharedIndex))
        }
        link.write("${channel.name}:MAPPING", NodeValue.IntVal(input.mappingIndex))
        analysisIndex(channel, input.analysis)?.let {
            link.write("${channel.name}:ANALYSIS", NodeValue.IntVal(it))
        }
        rebuildDescriptors()
        refreshState()
    }

    suspend fun setRange(channel: Channel, index: Int) {
        link.write("${channel.name}:RANGE_I", NodeValue.IntVal(index))
        refreshState()
    }

    suspend fun setSampleRate(index: Int) {
        link.write("SAMPLING:RATE", NodeValue.IntVal(index))
        refreshState()
    }

    suspend fun setBufferDepth(index: Int) {
        link.write("SAMPLING:DEPTH", NodeValue.IntVal(index))
        refreshState()
    }

    fun setMathMode(mode: MathMode) {
        _state.value = _state.value.copy(mathMode = mode)
    }

    /** Stores the present reading as the channel's zero, or clears it if one is already set. */
    suspend fun toggleZero(channel: Channel) {
        val current = link.tree.value("${channel.name}:OFFSET")?.asFloat ?: 0f
        val next = if (current == 0f) link.tree.value("${channel.name}:VALUE")?.asFloat ?: 0f else 0f
        link.write("${channel.name}:OFFSET", NodeValue.FloatVal(next))
        refreshState()
    }

    suspend fun setStreaming(on: Boolean) {
        link.write("SAMPLING:TRIGGER", NodeValue.IntVal(if (on) TRIGGER_STREAM else TRIGGER_PAUSE))
        _state.value = _state.value.copy(streaming = on)
    }

    suspend fun setName(name: String) {
        link.write("NAME", NodeValue.StringVal(name))
        refreshState()
    }

    suspend fun setLogging(on: Boolean) {
        link.write("LOG:ON", NodeValue.IntVal(if (on) 1 else 0))
        refreshState()
    }

    /**
     * Seconds between logged samples.
     *
     * The node is in whole seconds on the wire; the Java's API took milliseconds and divided by
     * 1000 on the way in and multiplied on the way out (MooshimeterDevice.java:792-798), which
     * silently rounded anything under a second to zero. This exposes seconds, since that is
     * what the meter actually stores.
     */
    suspend fun setLoggingIntervalSeconds(seconds: Int) {
        link.write("LOG:INTERVAL", NodeValue.IntVal(seconds.coerceAtLeast(1)))
        refreshState()
    }

    /** Logging status text, from the table at MooshimeterDevice.java:781-788. */
    fun loggingStatusMessage(status: Int): String = LOG_STATUS.getOrElse(status) { "UNKNOWN" }

    // ---- Power ----

    /**
     * Whether this firmware carries the REBOOT node at all.
     *
     * Read from the tree rather than assumed. Every other capability in this class degrades to
     * a missing menu entry on firmware that lacks it, and these two are commands with
     * consequences — offering a button that silently does nothing would be worse here than
     * anywhere else in the app.
     */
    val canReboot: Boolean get() = link.tree.node(REBOOT) != null

    /**
     * Restarts the meter. The link drops immediately and the meter comes back advertising a few
     * seconds later. `MooshimeterDevice.reboot` (legacy-app MooshimeterDevice.java:571-573).
     */
    suspend fun reboot(): Boolean = writeReboot(rebootChoice(REBOOT_NORMAL_NAMES, REBOOT_NORMAL))

    /**
     * Hibernates the meter and switches its radio off, so it stops advertising and cannot be
     * scanned for at all. Bridging the C and Ω inputs for ten seconds wakes it
     * (legacy-app PreferencesActivity.java:169-183).
     *
     * This is what to do before storing or posting a meter: the radio is what flattens the
     * cells while it sits in a drawer.
     */
    suspend fun enterShippingMode(): Boolean =
        writeReboot(rebootChoice(REBOOT_SHIPPING_NAMES, REBOOT_SHIPPING))

    /**
     * A CHOOSER's value is the *index* of the chosen child, so which number means "shipping
     * mode" is a property of the firmware, not a constant. The 2016 Java hardcoded 0 and 1
     * (MooshimeterDevice.java:571-577) and never recorded what it was choosing between; on the
     * 2018 firmware here the children are `NORMAL` and `SHIPMODE`, a name that appears nowhere
     * in the Java. So resolve the index by name, and fall back to the Java's constant only when
     * no name matches — that leaves unknown firmware no worse off than the legacy app was.
     */
    private fun rebootChoice(names: List<String>, fallback: Int): Int {
        val node = link.tree.node(REBOOT) ?: return fallback
        names.forEach { name -> node.child(name)?.let { return it.indexInParent } }
        MeterLog.current.w(
            "Mooshimeter",
            "$REBOOT has no child named ${names.joinToString("/")} — falling back to index " +
                "$fallback. Its children are: ${node.children.joinToString { it.name }}",
        )
        return fallback
    }

    /**
     * The write is not awaited. A reboot tears the link down as the meter acts on the byte, so
     * awaiting the echo would spend the full 2 s timeout and log "the meter did not answer" for
     * a command that worked — and delay tearing the link down by two seconds with the meter
     * already gone. (A meter that *doesn't* act, as when shipping mode fails, does echo the
     * write back; the echo is simply not worth waiting for either way.)
     */
    private suspend fun writeReboot(choice: Int): Boolean {
        if (!canReboot) {
            MeterLog.current.e("Mooshimeter", "This firmware has no $REBOOT node")
            return false
        }
        link.write(REBOOT, NodeValue.IntVal(choice), awaitEcho = false)
        return true
    }

    // ---- Autorange ----

    private suspend fun maybeAutorange() {
        val now = System.currentTimeMillis()
        if (now - lastAutorangeAt < AUTORANGE_COOLDOWN_MILLIS) return
        lastAutorangeAt = now

        val prefs = preferences()
        for (channel in listOf(Channel.CH1, Channel.CH2)) {
            if (prefs.autoRange[channel] != true) continue
            val ranges = _state.value.ranges[channel]?.map { it.max } ?: continue
            val index = link.tree.value("${channel.name}:RANGE_I")?.asInt ?: continue
            val value = link.tree.value("${channel.name}:VALUE")?.asFloat ?: continue
            val offset = link.tree.value("${channel.name}:OFFSET")?.asFloat ?: 0f

            Autorange.decide(index, ranges, value, offset)?.let { setRange(channel, it) }
        }

        val rmsActive = listOf("CH1", "CH2").any { link.tree.chosenName("$it:ANALYSIS") == "RMS" }
        val targets = Autorange.samplingTargets(rmsActive)

        if (prefs.autoRate && link.tree.chosenName("SAMPLING:RATE") != targets.rateHz) {
            indexOfChoice("SAMPLING:RATE", targets.rateHz)?.let { setSampleRate(it) }
        }
        if (prefs.autoDepth && link.tree.chosenName("SAMPLING:DEPTH") != targets.depthSamples) {
            indexOfChoice("SAMPLING:DEPTH", targets.depthSamples)?.let { setBufferDepth(it) }
        }
    }

    // ---- Tree reflection ----

    /**
     * Builds the input list by reading the tree rather than hardcoding it, so an input the
     * firmware does not offer simply does not appear.
     *
     * A LINK child of `MAPPING` is expanded into the inputs it points at rather than listed as
     * an input itself. Without that, real firmware offers a bare "SHARED" entry that measures
     * nothing and resistance, diode and aux voltage are unreachable — which is exactly what a
     * 2018 meter did on first contact. The simulator had duplicated those inputs under each
     * channel and so never showed it.
     */
    private fun rebuildDescriptors() {
        val inputs = mutableMapOf<Channel, List<InputDescriptor>>()
        for (channel in listOf(Channel.CH1, Channel.CH2)) {
            val mapping = link.tree.node("${channel.name}:MAPPING") ?: continue
            val descriptors = mutableListOf<InputDescriptor>()

            mapping.children.forEachIndexed { index, node ->
                if (node.type == NodeType.LINK) {
                    val target = link.tree.resolve(node) ?: run {
                        MeterLog.current.e("Mooshimeter", "LINK ${node.path} points nowhere")
                        return@forEachIndexed
                    }
                    target.children.forEachIndexed { sharedIndex, sharedNode ->
                        descriptors += describe(
                            node = sharedNode,
                            mappingIndex = index,
                            shared = true,
                            sharedPath = node.name,
                            sharedIndex = sharedIndex,
                        )
                    }
                } else {
                    descriptors += describe(node, index, shared = false)
                }
            }
            inputs[channel] = descriptors
        }
        _state.value = _state.value.copy(inputs = inputs)
    }

    /** One tree node turned into the one or two inputs it offers, DC and where valid AC. */
    private fun describe(
        node: ConfigNode,
        mappingIndex: Int,
        shared: Boolean,
        sharedPath: String? = null,
        sharedIndex: Int? = null,
    ): List<InputDescriptor> {
        val units = unitsFor(node.name)
        val ranges = RangeLabels.rangesOf(node, units)
        // AC variants exist only where the firmware offers an RMS analysis.
        val analyses = if (node.name in AC_CAPABLE) listOf("MEAN", "RMS") else listOf("MEAN")
        return analyses.map { analysis ->
            InputDescriptor(
                name = displayName(node.name, analysis),
                mappingIndex = mappingIndex,
                mappingName = node.name,
                analysis = analysis,
                units = units,
                shared = shared,
                ranges = ranges,
                sharedPath = sharedPath,
                sharedIndex = sharedIndex,
            )
        }
    }

    private fun refreshState() {
        val tree = link.tree
        val ranges = mutableMapOf<Channel, List<RangeDescriptor>>()
        val selectedInputs = mutableMapOf<Channel, Int>()
        val selectedRanges = mutableMapOf<Channel, Int>()
        val offsets = mutableMapOf<Channel, Float>()
        val readings = mutableMapOf<Channel, MeterReading>()

        for (channel in listOf(Channel.CH1, Channel.CH2)) {
            selectedInputs[channel] = currentInputIndex(channel)
            ranges[channel] = selectedInput(channel)?.ranges ?: emptyList()
            selectedRanges[channel] = tree.value("${channel.name}:RANGE_I")?.asInt ?: 0
            offsets[channel] = tree.value("${channel.name}:OFFSET")?.asFloat ?: 0f
            readings[channel] = readingFor(channel)
        }

        _state.value = _state.value.copy(
            name = tree.value("NAME")?.asString ?: _state.value.name,
            pcbVersion = tree.value("PCB_VERSION")?.asInt ?: 0,
            batteryVolts = tree.value("BAT_V")?.asFloat ?: 0f,
            ranges = ranges,
            selectedInput = selectedInputs,
            selectedRange = selectedRanges,
            offsets = offsets,
            readings = readings + (Channel.MATH to mathReading()),
            sampleRates = childNames("SAMPLING:RATE"),
            sampleRateIndex = tree.value("SAMPLING:RATE")?.asInt ?: 0,
            bufferDepths = childNames("SAMPLING:DEPTH"),
            bufferDepthIndex = tree.value("SAMPLING:DEPTH")?.asInt ?: 0,
            loggingOn = (tree.value("LOG:ON")?.asInt ?: 0) != 0,
            loggingStatus = tree.value("LOG:STATUS")?.asInt ?: 0,
            loggingIntervalSeconds = tree.value("LOG:INTERVAL")?.asInt ?: 1,
        )
    }

    fun selectedInput(channel: Channel): InputDescriptor? =
        _state.value.inputs[channel]?.getOrNull(currentInputIndex(channel))

    private fun currentInputIndex(channel: Channel): Int {
        val mappingIndex = link.tree.value("${channel.name}:MAPPING")?.asInt ?: 0
        val analysis = link.tree.chosenName("${channel.name}:ANALYSIS") ?: "MEAN"
        val list = _state.value.inputs[channel] ?: return 0

        // Several descriptors can share a mapping index when it points at the shared subtree,
        // so the shared chooser's own position is part of the identity.
        fun matches(descriptor: InputDescriptor): Boolean {
            if (descriptor.mappingIndex != mappingIndex) return false
            val sharedPath = descriptor.sharedPath ?: return true
            return descriptor.sharedIndex == (link.tree.value(sharedPath)?.asInt ?: 0)
        }

        val match = list.indexOfFirst { matches(it) && it.analysis == analysis }
        return if (match >= 0) match else list.indexOfFirst { matches(it) }.coerceAtLeast(0)
    }

    private fun rangeMax(channel: Channel): Float {
        val ranges = selectedInput(channel)?.ranges ?: return 0f
        val index = link.tree.value("${channel.name}:RANGE_I")?.asInt ?: 0
        val max = ranges.getOrNull(index)?.max ?: return 0f
        return Autorange.UPPER_FACTOR * max
    }

    private fun currentEnob(channel: Channel, input: InputDescriptor): Float = Enob.forChannel(
        sampleRateIndex = link.tree.value("SAMPLING:RATE")?.asInt ?: 0,
        bufferDepth = link.tree.chosenName("SAMPLING:DEPTH")?.toIntOrNull() ?: 1,
        pcbVersion = link.tree.value("PCB_VERSION")?.asInt ?: 0,
        channel = channel,
        inputMappingName = input.mappingName,
    )

    private fun childNames(path: String): List<String> =
        link.tree.node(path)?.children?.map { it.name } ?: emptyList()

    private fun indexOfChoice(path: String, name: String): Int? =
        link.tree.node(path)?.children?.indexOfFirst { it.name == name }?.takeIf { it >= 0 }

    private fun analysisIndex(channel: Channel, analysis: String): Int? =
        indexOfChoice("${channel.name}:ANALYSIS", analysis)

    private fun unitsFor(mappingName: String): String = when (mappingName) {
        "CURRENT" -> "A"
        "VOLTAGE", "AUX_V", "DIODE" -> "V"
        "TEMP" -> "K"
        "RESISTANCE" -> OHM
        else -> ""
    }

    private fun displayName(mappingName: String, analysis: String): String {
        val base = when (mappingName) {
            "CURRENT" -> "CURRENT"
            "VOLTAGE" -> "VOLTAGE"
            "AUX_V" -> "AUX VOLTAGE"
            "TEMP" -> "INTERNAL TEMPERATURE"
            "RESISTANCE" -> "RESISTANCE"
            "DIODE" -> "DIODE DROP"
            else -> mappingName
        }
        return if (mappingName in AC_CAPABLE) "$base ${if (analysis == "RMS") "AC" else "DC"}" else base
    }

    /**
     * Continuity buzzer trigger: a diode reading under 100 mV.
     * `MooshimeterDevice.java:263-272`.
     */
    fun shouldSoundContinuity(): Boolean = listOf(Channel.CH1, Channel.CH2).any { channel ->
        val input = selectedInput(channel) ?: return@any false
        if (input.mappingName != "DIODE") return@any false
        abs(link.tree.value("${channel.name}:VALUE")?.asFloat ?: 1f) < CONTINUITY_THRESHOLD_VOLTS
    }

    companion object {
        const val OHM = "Ω"
        const val INVALID_INPUTS = "INVALID INPUTS"
        const val CONTINUITY_THRESHOLD_VOLTS = 0.1f

        private const val TRIGGER_PAUSE = 0
        private const val TRIGGER_STREAM = 2
        private const val AUTORANGE_COOLDOWN_MILLIS = 500L

        /** The node the heartbeat reads. Harmless, cheap, and always present. */
        const val PCB_VERSION = "PCB_VERSION"

        /**
         * The reboot chooser. The Java sent the command strings "REBOOT 0" and "REBOOT 1"
         * (MooshimeterDevice.java:571-577); these indices are only the fallback now, see
         * [rebootChoice]. `SHIPMODE` is what 2018 firmware calls the second choice — the
         * `SHIPPING` spelling is the Java's assumption, kept in case older firmware uses it.
         */
        const val REBOOT = "REBOOT"
        private const val REBOOT_NORMAL = 0
        private const val REBOOT_SHIPPING = 1
        private val REBOOT_NORMAL_NAMES = listOf("NORMAL")
        private val REBOOT_SHIPPING_NAMES = listOf("SHIPMODE", "SHIPPING")

        /**
         * Half the meter's 20 s patience, so one lost packet does not cost the link.
         * Both values are the Java's (MooshimeterDevice.java:538, :550).
         */
        const val HEARTBEAT_PERIOD_MILLIS = 10_000L
        const val HEARTBEAT_FIRST_DELAY_MILLIS = 1_000L

        /** Roughly 8 s of headroom at the meter's fastest stream rate. */
        private const val SAMPLE_BUFFER = 1024

        private val AC_CAPABLE = setOf("CURRENT", "VOLTAGE", "AUX_V")
        private val SHARED_INPUTS = setOf("AUX_V", "RESISTANCE", "DIODE")

        private val LOG_STATUS = listOf(
            "OK", "NO MEDIA", "MOUNT FAIL", "INSUFFICIENT SPACE", "WRITE ERROR", "END OF FILE",
        )
    }
}
