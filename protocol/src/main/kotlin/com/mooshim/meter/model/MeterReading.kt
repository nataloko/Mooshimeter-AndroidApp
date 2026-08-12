package com.mooshim.meter.model

import com.mooshim.meter.protocol.MeterLog
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/**
 * A value with its units, significant-figure count, and the range it was measured on.
 *
 * Ported from legacy-app common/MeterReading.java. The formatting rules are user-visible and
 * are asserted in MeterReadingTest; change them only against hardware.
 */
class MeterReading(
    val value: Float,
    val digits: Int = 0,
    val max: Float = 0f,
    val units: String = "",
) {
    private val formatMultiplier: Float
    private val prefixIndex: Int
    private val format: DecimalFormat

    init {
        // Note: the constructor's local `max` is clamped to 1 so log10 stays finite, but the
        // *field* keeps the original 0. That distinction is load-bearing — see toString.
        val scaleFrom = if (max == 0f) 1f else max

        var high = log10(scaleFrom.toDouble()).toInt() // truncates toward zero, as Java's (int)
        var multiplier = 1f
        var prefix = NO_PREFIX_INDEX

        while (high > 3) {
            prefix++
            high -= 3
            multiplier /= 1000f
        }
        while (high <= 0) {
            prefix--
            high += 3
            multiplier *= 1000f
        }

        // Real ranges (µA up to ~1 kA) never leave the table, but a bogus max would have
        // thrown ArrayIndexOutOfBounds out of toString in the Java. Clamp and say so.
        if (prefix !in PREFIXES.indices) {
            MeterLog.current.w(
                TAG,
                "Range max $max needs SI prefix index $prefix, outside ${PREFIXES.toList()}; clamping",
            )
        }
        prefixIndex = prefix.coerceIn(PREFIXES.indices)
        formatMultiplier = multiplier

        format = DecimalFormat(
            buildString {
                repeat(high) { append('0') }
                append('.')
                repeat(digits - high) { append('0') }
            },
            DecimalFormatSymbols(Locale.US),
        )
    }

    /**
     * The display string.
     *
     * A zero [max] yields the bare units. That looks like a degenerate case but it is the
     * mechanism behind the "INVALID INPUTS" and "PENDING" placeholders the meter screen shows
     * for an unusable math channel, so it must be preserved.
     */
    override fun toString(): String {
        if (max == 0f) return units
        if (abs(value) > OUT_OF_RANGE_FACTOR * max) return OUT_OF_RANGE

        return buildString {
            // Leading space reserves the sign column so the reading does not jitter sideways
            // as it crosses zero.
            if (value >= 0) append(' ')
            append(format.format(value * formatMultiplier))
            append(PREFIXES[prefixIndex])
            append(units)
        }
    }

    /** True when the value is beyond what this range can represent. */
    val isOutOfRange: Boolean get() = max != 0f && abs(value) > OUT_OF_RANGE_FACTOR * max

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is MeterReading &&
                value == other.value && digits == other.digits &&
                max == other.max && units == other.units
            )

    override fun hashCode(): Int {
        var result = value.hashCode()
        result = 31 * result + digits
        result = 31 * result + max.hashCode()
        result = 31 * result + units.hashCode()
        return result
    }

    companion object {
        private const val TAG = "MeterReading"

        /** Index of the empty prefix in [PREFIXES]. */
        private const val NO_PREFIX_INDEX = 3
        private val PREFIXES = arrayOf("n", "μ", "m", "", "k", "M", "G")

        /**
         * Display goes to OUT OF RANGE past 1.2x the range max. Note the max passed in is
         * already 1.1x the nominal range (MooshimeterDevice.getMaxRangeForChannel), so the
         * threshold a user actually sees is 1.32x nominal.
         */
        const val OUT_OF_RANGE_FACTOR = 1.2f
        const val OUT_OF_RANGE = "OUT OF RANGE"

        /** Significant digits implied by an effective-number-of-bits figure. */
        fun digitsForEnob(enob: Float): Int = log10(2.0.pow(enob.toDouble())).toInt()

        /**
         * Product of two readings, used for apparent power (V x A).
         *
         * Units are concatenated then sorted, so "V" x "A" becomes "AV", which is then special
         * cased to "W". MeterReading.java:99-112.
         */
        fun multiply(a: MeterReading, b: MeterReading): MeterReading {
            val units = (a.units + b.units).toCharArray().apply { sort() }.concatToString()
            return MeterReading(
                value = a.value * b.value,
                digits = (a.digits + b.digits) / 2,
                max = a.max * b.max,
                units = if (units == "AV") "W" else units,
            )
        }
    }
}
