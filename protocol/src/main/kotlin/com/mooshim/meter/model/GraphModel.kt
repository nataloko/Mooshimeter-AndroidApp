package com.mooshim.meter.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Which trace a value or a gesture belongs to. */
enum class GraphChannel { CH1, CH2 }

/**
 * Per-channel display mode.
 *
 * Ported from `GraphingActivity.ChDispModes` (legacy-app GraphingActivity.java:60-64). AUTO
 * fits the y axis to the data, and while it does, y gestures for that channel are ignored —
 * otherwise a pan would be undone on the next repaint.
 */
enum class ChannelDisplayMode { OFF, MANUAL, AUTO }

object GraphDefaults {
    /** Ring buffer capacity per trace. `maxNumberOfPoints`, GraphingActivity.java:89. */
    const val MAX_POINTS = 10_000

    /** `maxNumberOfPointsOnScreen`, GraphingActivity.java:90. */
    const val POINTS_ON_SCREEN = 50

    /**
     * Floor on the assumed sample interval, GraphingActivity.java:517-519.
     *
     * The meter can sample far faster than it can deliver: in stream mode the packet rate is
     * limited by the BLE connection interval, so a window sized from the nominal sample rate
     * would be far narrower than the data actually arriving.
     */
    const val MIN_SAMPLE_SECONDS = 0.050f
}

/** A rectangle in data space. Top is the larger y, as on screen. */
data class Viewport(
    val left: Float,
    val right: Float,
    val bottom: Float,
    val top: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = top - bottom

    /** Widens a degenerate span so a flat trace still has something to draw against. */
    fun padded(fraction: Float = 0.1f): Viewport {
        if (height > 0f) {
            val pad = height * fraction
            return copy(bottom = bottom - pad, top = top + pad)
        }
        // A perfectly steady reading: fall back to a span proportional to the value itself,
        // and to a fixed one at exactly zero.
        val pad = if (abs(top) > 0f) abs(top) * fraction else 1f
        return copy(bottom = bottom - pad, top = top + pad)
    }
}

/**
 * One trace, as a fixed-capacity ring of (x, y).
 *
 * Two `FloatArray`s rather than a list of point objects: at 10,000 points per channel this is
 * the difference between two 40 kB allocations and 20,000 boxed objects churning through the
 * young generation while the graph redraws.
 */
class GraphSeries(val capacity: Int = GraphDefaults.MAX_POINTS) {

    private val xs = FloatArray(capacity)
    private val ys = FloatArray(capacity)
    private var head = 0

    var size: Int = 0
        private set

    fun add(x: Float, y: Float) {
        xs[head] = x
        ys[head] = y
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    fun clear() {
        head = 0
        size = 0
    }

    private fun index(i: Int): Int = (head - size + i + capacity) % capacity

    fun x(i: Int): Float = xs[index(i)]
    fun y(i: Int): Float = ys[index(i)]

    val latestX: Float? get() = if (size == 0) null else x(size - 1)
    val latestY: Float? get() = if (size == 0) null else y(size - 1)

    /**
     * Index of the first point at or after [xValue].
     *
     * Binary search: x is non-decreasing because samples arrive in time order, and the graph
     * looks this up on every frame.
     */
    fun firstIndexAtOrAfter(xValue: Float): Int {
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (x(mid) < xValue) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** The y range over points inside [left, right], or null if none are. */
    fun yBounds(left: Float, right: Float): Viewport? {
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        var found = false
        var i = firstIndexAtOrAfter(left)
        while (i < size && x(i) <= right) {
            lo = min(lo, y(i))
            hi = max(hi, y(i))
            found = true
            i++
        }
        return if (found) Viewport(left, right, lo, hi) else null
    }
}

object GraphWindow {

    /**
     * How many seconds of data the x axis shows.
     *
     * Ported from GraphingActivity.java:511-521.
     */
    fun widthSeconds(
        bufferDepth: Int,
        sampleRateHz: Int,
        bufferMode: Boolean,
        pointsOnScreen: Int = GraphDefaults.POINTS_ON_SCREEN,
    ): Float {
        if (sampleRateHz <= 0) return 1f
        val sampleSeconds = bufferDepth.toFloat() / sampleRateHz

        // In buffer mode one packet *is* the window: the whole captured buffer is the point.
        if (bufferMode) return if (sampleSeconds > 0f) sampleSeconds else 1f

        return pointsOnScreen * max(sampleSeconds, GraphDefaults.MIN_SAMPLE_SECONDS)
    }

    /**
     * Which channel a gesture drives, decided once from where it started.
     *
     * This is the whole of `dispatchTouchEvent` (legacy-app GraphingActivity.java:383-439)
     * reduced to its actual rule. That method obtained a second MotionEvent, rewrote its y
     * coordinate, suppressed pointer-down and pointer-up events, and forwarded to one of two
     * overlapping chart views; the rule it implemented is just this.
     *
     * Ownership is fixed at the initial touch and never re-evaluated, so dragging across the
     * midline keeps adjusting the channel you started on rather than swapping halfway.
     */
    fun ownerOf(downX: Float, widthPx: Float): GraphChannel =
        if (downX < widthPx / 2f) GraphChannel.CH1 else GraphChannel.CH2

    /**
     * Applies a horizontal pan. x is shared, so this moves both traces together.
     *
     * [dxData] is in data units and moves in the opposite direction to the finger — dragging
     * left reveals later data.
     */
    fun panX(viewport: Viewport, dxData: Float): Viewport =
        viewport.copy(left = viewport.left + dxData, right = viewport.right + dxData)

    /** Applies a vertical pan, which only ever affects the channel that owns the gesture. */
    fun panY(viewport: Viewport, dyData: Float, mode: ChannelDisplayMode): Viewport =
        if (mode != ChannelDisplayMode.MANUAL) viewport
        else viewport.copy(bottom = viewport.bottom + dyData, top = viewport.top + dyData)

    /** Zooms about a data-space focus, clamping so a viewport can never invert or vanish. */
    fun zoom(viewport: Viewport, scale: Float, focusX: Float, focusY: Float, vertical: Boolean): Viewport {
        val s = scale.coerceIn(MIN_ZOOM_STEP, MAX_ZOOM_STEP)
        val left = focusX - (focusX - viewport.left) / s
        val right = focusX + (viewport.right - focusX) / s
        if (!vertical) return viewport.copy(left = left, right = right)

        return viewport.copy(
            left = left,
            right = right,
            bottom = focusY - (focusY - viewport.bottom) / s,
            top = focusY + (viewport.top - focusY) / s,
        )
    }

    private const val MIN_ZOOM_STEP = 0.1f
    private const val MAX_ZOOM_STEP = 10f
}

/**
 * Axis tick labels.
 *
 * One SI prefix is chosen for the whole axis from its span, not per tick, so the numbers down
 * an axis stay directly comparable. Without this an out-of-range resistance trace labels its
 * axis "15166957568Ω", which is both unreadable and wide enough to collide with the plot —
 * seen on a real meter with open probes on the 10 MΩ range.
 */
object AxisFormat {
    private val PREFIXES = arrayOf("p", "n", "μ", "m", "", "k", "M", "G", "T")

    /** Index of the empty prefix, i.e. a scale of 1. */
    private const val UNITY = 4

    fun tick(value: Float, span: Float, divisions: Int = 4): String {
        if (!value.isFinite()) return "—"
        if (!span.isFinite() || span <= 0f) return "%.2f".format(value)

        var scale = 1f
        var index = UNITY
        while (span / scale >= 1000f && index < PREFIXES.lastIndex) {
            scale *= 1000f
            index++
        }
        while (span / scale < 1f && index > 0) {
            scale /= 1000f
            index--
        }

        val step = span / scale / divisions
        val decimals = when {
            step >= 10f -> 0
            step >= 1f -> 1
            step >= 0.1f -> 2
            else -> 3
        }
        val scaled = value / scale
        // Avoid rendering "-0.00" for a tick that is zero to within the step.
        val shown = if (kotlin.math.abs(scaled) < step / 1000f) 0f else scaled
        return "%.${decimals}f".format(shown) + PREFIXES[index]
    }
}
