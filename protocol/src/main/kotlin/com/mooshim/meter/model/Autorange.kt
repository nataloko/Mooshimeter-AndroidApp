package com.mooshim.meter.model

import kotlin.math.abs

/**
 * Client-side autoranging.
 *
 * The meter does not range itself; the phone watches the reading and pushes a new range index
 * when it drifts out of the current one's comfortable band.
 *
 * Ported from `MooshimeterDevice.applyAutorange` / `bumpRange` / `getMin/MaxRangeForChannel`
 * (legacy-app MooshimeterDevice.java:604-679).
 */
object Autorange {

    /** Display headroom above the nominal range. Also what [MeterReading.max] is given. */
    const val UPPER_FACTOR = 1.1f

    /** Slack below the next range down, so the range does not oscillate at the boundary. */
    const val LOWER_FACTOR = 0.9f

    /**
     * The value above which the current range is considered overrun.
     * `getMaxRangeForChannel`: 1.1 x the current range's nominal maximum.
     */
    fun upperBound(rangeMaxima: List<Float>, index: Int): Float =
        UPPER_FACTOR * rangeMaxima[index]

    /**
     * The value below which a smaller range would do.
     *
     * `getMinRangeForChannel`: 0.9 x the *next range down*, or 0.9 x the current range when
     * already at the bottom — which makes the bottom range's lower bound unreachable, so it
     * never tries to shrink past index 0.
     */
    fun lowerBound(rangeMaxima: List<Float>, index: Int): Float =
        LOWER_FACTOR * rangeMaxima[if (index > 0) index - 1 else index]

    /**
     * Decides the range index to move to, or null to stay put.
     *
     * [offset] is the user's stored zero for the channel and is added before comparing,
     * matching `applyAutorange`'s `getValue(c).value + getOffset(c).value`.
     */
    fun decide(
        currentIndex: Int,
        rangeMaxima: List<Float>,
        value: Float,
        offset: Float = 0f,
    ): Int? {
        if (rangeMaxima.isEmpty()) return null
        if (currentIndex !in rangeMaxima.indices) return null

        val magnitude = abs(value + offset)

        if (magnitude > upperBound(rangeMaxima, currentIndex)) {
            // Already on the largest range: nothing to expand into.
            if (currentIndex == rangeMaxima.lastIndex) return null
            return currentIndex + 1
        }
        if (magnitude < lowerBound(rangeMaxima, currentIndex)) {
            if (currentIndex == 0) return null
            return currentIndex - 1
        }
        return null
    }

    /**
     * Sampling rate and buffer depth the meter should use, given whether either channel is
     * computing RMS. RMS needs a fast, deep capture to be meaningful; DC does not.
     *
     * Returned as the chooser's *name* rather than its index. The Java hardcoded indices
     * ("SAMPLING:RATE 5", "SAMPLING:DEPTH 3" — MooshimeterDevice.java:659-675), which silently
     * selects the wrong setting if a firmware revision ever reorders the choices. The device
     * layer looks these names up in the tree instead.
     */
    fun samplingTargets(rmsActive: Boolean): SamplingTargets =
        if (rmsActive) SamplingTargets("4000", "256") else SamplingTargets("125", "64")

    data class SamplingTargets(val rateHz: String, val depthSamples: String)
}
