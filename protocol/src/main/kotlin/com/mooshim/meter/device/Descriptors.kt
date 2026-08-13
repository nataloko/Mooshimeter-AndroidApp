package com.mooshim.meter.device

import com.mooshim.meter.protocol.ConfigNode

enum class Channel { CH1, CH2, MATH }

/**
 * One thing a channel can measure, e.g. "CURRENT AC".
 *
 * [mappingIndex] selects it on CHx:MAPPING and [analysis] on CHx:ANALYSIS, so switching input
 * is two writes. Ported from `MooshimeterDevice.makeInputDescriptor`.
 */
data class InputDescriptor(
    val name: String,
    val mappingIndex: Int,
    val mappingName: String,
    val analysis: String,
    val units: String,
    val shared: Boolean,
    val ranges: List<RangeDescriptor>,
    /**
     * Where a shared input lives.
     *
     * Both channels reach aux voltage, resistance and diode through one shared subtree, pointed
     * at by a LINK under `CHx:MAPPING`. Selecting one is therefore two writes, not one: the
     * channel's MAPPING has to pick the link, and the shared chooser has to pick the input.
     * `MooshimeterDevice.makeInputDescriptor` kept the same pair of nodes (legacy-app
     * MooshimeterDevice.java:167-180).
     */
    val sharedPath: String? = null,
    val sharedIndex: Int? = null,
) {
    /** True for temperature inputs, which the meter reports in Kelvin. */
    val isTemperature: Boolean get() = units == "K"
}

/** One selectable range on an input. [max] is the firmware's own name for the node. */
data class RangeDescriptor(val max: Float, val label: String)

/** Derived quantities computed from both channels rather than measured directly. */
enum class MathMode(val displayName: String, val units: String) {
    REAL_POWER("REAL POWER", "W"),
    APPARENT_POWER("APPARENT POWER", "W"),
    POWER_FACTOR("POWER FACTOR", ""),
    THERMOCOUPLE_K("THERMOCOUPLE K", "K"),
}

object RangeLabels {
    private val PREFIXES = arrayOf("n", "μ", "m", "", "k", "M", "G")

    /** Drops a trailing ".0" so ranges read "60V" rather than "60.0V". */
    fun cleanFloat(value: Float): String =
        if (value == value.toLong().toFloat()) value.toLong().toString() else value.toString()

    /**
     * Scales a range maximum into 1..999 with an SI prefix, e.g. 0.001 -> "1m".
     * Ported from `MooshimeterDevice.toRangeLabel` (legacy-app MooshimeterDevice.java:89-101).
     */
    fun forMax(max: Float): String {
        var scaled = max
        var prefix = 3
        while (scaled >= 1000f && prefix < PREFIXES.lastIndex) {
            scaled /= 1000f
            prefix++
        }
        while (scaled < 1f && prefix > 0) {
            scaled *= 1000f
            prefix--
        }
        return cleanFloat(scaled) + PREFIXES[prefix]
    }

    /** Range maxima are the firmware's node names, parsed as floats. */
    fun rangesOf(inputNode: ConfigNode, units: String): List<RangeDescriptor> =
        inputNode.children.mapNotNull { child ->
            child.name.toFloatOrNull()?.let { RangeDescriptor(it, forMax(it) + units) }
        }
}

/**
 * Effective number of bits, used only to decide how many digits to show.
 *
 * From the ADS1292 datasheet plus empirical correction, per
 * `MooshimeterDevice.getEnob` (legacy-app MooshimeterDevice.java:691-714).
 */
object Enob {
    /** Indexed by sample-rate index: 125, 250, 500, 1000, 2000, 4000, 8000 Hz. */
    private val BASE = floatArrayOf(20.10f, 19.58f, 19.11f, 18.49f, 17.36f, 14.91f, 12.53f)

    fun forChannel(
        sampleRateIndex: Int,
        bufferDepth: Int,
        pcbVersion: Int,
        channel: Channel,
        inputMappingName: String,
    ): Float {
        val base = BASE.getOrElse(sampleRateIndex) { BASE.last() }
        // Oversampling buys one bit per factor of four.
        val oversampling = if (bufferDepth > 0) {
            (Math.log(bufferDepth.toDouble()) / Math.log(4.0)).toFloat()
        } else {
            0f
        }
        var enob = base + oversampling

        // RevH's current-sense chopper noise dominates, so CH1 current is worth two bits less.
        if (pcbVersion == 7 && channel == Channel.CH1 && inputMappingName == "CURRENT") {
            enob -= 2f
        }
        return enob
    }
}
