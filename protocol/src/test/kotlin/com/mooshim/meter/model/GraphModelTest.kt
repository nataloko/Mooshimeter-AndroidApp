package com.mooshim.meter.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphSeriesTest {

    @Test
    fun `points come back in insertion order`() {
        val series = GraphSeries(capacity = 8)
        repeat(5) { series.add(it.toFloat(), it * 2f) }

        assertEquals(5, series.size)
        assertEquals(0f, series.x(0), 0f)
        assertEquals(8f, series.y(4), 0f)
        assertEquals(4f, series.latestX!!, 0f)
    }

    @Test
    fun `the oldest points fall off once capacity is reached`() {
        val series = GraphSeries(capacity = 4)
        repeat(7) { series.add(it.toFloat(), it.toFloat()) }

        assertEquals(4, series.size)
        // 0..2 have been overwritten; the window is 3..6.
        assertEquals(3f, series.x(0), 0f)
        assertEquals(6f, series.x(3), 0f)
        assertEquals(6f, series.latestX!!, 0f)
    }

    @Test
    fun `an empty series has no latest point`() {
        val series = GraphSeries(capacity = 4)
        assertNull(series.latestX)
        assertNull(series.yBounds(0f, 10f))
    }

    @Test
    fun `y bounds cover only the points inside the window`() {
        val series = GraphSeries(capacity = 100)
        // A ramp from 0..9 at one point per second.
        repeat(10) { series.add(it.toFloat(), it.toFloat()) }

        val bounds = series.yBounds(3f, 6f)!!
        assertEquals(3f, bounds.bottom, 0f)
        assertEquals(6f, bounds.top, 0f)

        assertNull("a window past the data has no bounds", series.yBounds(50f, 60f))
    }

    @Test
    fun `binary search finds the window start after wraparound`() {
        val series = GraphSeries(capacity = 4)
        repeat(7) { series.add(it.toFloat(), it.toFloat()) }

        // Holding 3,4,5,6.
        assertEquals(0, series.firstIndexAtOrAfter(3f))
        assertEquals(2, series.firstIndexAtOrAfter(5f))
        assertEquals(4, series.firstIndexAtOrAfter(99f))
        assertEquals(0, series.firstIndexAtOrAfter(-1f))
    }
}

class GraphWindowTest {

    @Test
    fun `window width uses the sample interval floor in stream mode`() {
        // 64 samples at 125 Hz is 512 ms per point, well over the floor.
        assertEquals(
            50 * 0.512f,
            GraphWindow.widthSeconds(bufferDepth = 64, sampleRateHz = 125, bufferMode = false),
            1e-4f,
        )

        // 32 samples at 8 kHz is 4 ms, which the 50 ms floor replaces — the connection
        // interval, not the ADC, sets how fast points actually arrive.
        assertEquals(
            50 * GraphDefaults.MIN_SAMPLE_SECONDS,
            GraphWindow.widthSeconds(bufferDepth = 32, sampleRateHz = 8000, bufferMode = false),
            1e-4f,
        )
    }

    @Test
    fun `buffer mode shows exactly one buffer and ignores the floor`() {
        // The point of buffer mode is to see the captured waveform, so 32 samples at 8 kHz is
        // a 4 ms window, not 50 ms.
        assertEquals(
            0.004f,
            GraphWindow.widthSeconds(bufferDepth = 32, sampleRateHz = 8000, bufferMode = true),
            1e-6f,
        )
    }

    @Test
    fun `an unknown sample rate does not divide by zero`() {
        assertEquals(1f, GraphWindow.widthSeconds(64, 0, false), 0f)
        assertEquals(1f, GraphWindow.widthSeconds(0, 125, true), 0f)
    }

    @Test
    fun `the left half drives CH1 and the right half CH2`() {
        assertEquals(GraphChannel.CH1, GraphWindow.ownerOf(0f, 1000f))
        assertEquals(GraphChannel.CH1, GraphWindow.ownerOf(499f, 1000f))
        assertEquals(GraphChannel.CH2, GraphWindow.ownerOf(500f, 1000f))
        assertEquals(GraphChannel.CH2, GraphWindow.ownerOf(1000f, 1000f))
    }

    @Test
    fun `a vertical pan is ignored unless the channel is in manual mode`() {
        val vp = Viewport(0f, 10f, 0f, 10f)

        assertEquals(
            Viewport(0f, 10f, 2f, 12f),
            GraphWindow.panY(vp, 2f, ChannelDisplayMode.MANUAL),
        )
        // AUTO refits the y axis every frame, so honouring a pan would only make the graph
        // jump back on the next repaint.
        assertEquals(vp, GraphWindow.panY(vp, 2f, ChannelDisplayMode.AUTO))
        assertEquals(vp, GraphWindow.panY(vp, 2f, ChannelDisplayMode.OFF))
    }

    @Test
    fun `a horizontal pan moves both edges by the same amount`() {
        val panned = GraphWindow.panX(Viewport(0f, 10f, -1f, 1f), 3f)
        assertEquals(3f, panned.left, 0f)
        assertEquals(13f, panned.right, 0f)
        assertEquals("y must not move", -1f, panned.bottom, 0f)
    }

    @Test
    fun `zoom keeps the focus point fixed`() {
        val vp = Viewport(0f, 10f, 0f, 10f)
        val zoomed = GraphWindow.zoom(vp, scale = 2f, focusX = 5f, focusY = 5f, vertical = true)

        assertEquals(2.5f, zoomed.left, 1e-4f)
        assertEquals(7.5f, zoomed.right, 1e-4f)
        assertEquals(2.5f, zoomed.bottom, 1e-4f)
        assertEquals(7.5f, zoomed.top, 1e-4f)
    }

    @Test
    fun `a horizontal-only zoom leaves y alone`() {
        val vp = Viewport(0f, 10f, 0f, 10f)
        val zoomed = GraphWindow.zoom(vp, scale = 2f, focusX = 0f, focusY = 5f, vertical = false)

        assertEquals(0f, zoomed.left, 1e-4f)
        assertEquals(5f, zoomed.right, 1e-4f)
        assertEquals(0f, zoomed.bottom, 0f)
        assertEquals(10f, zoomed.top, 0f)
    }

    @Test
    fun `zoom is clamped so a viewport cannot invert or vanish`() {
        val vp = Viewport(0f, 10f, 0f, 10f)
        // A wild scale from a stray pinch must not produce right <= left.
        for (scale in listOf(0f, 1e-9f, 1e9f, Float.MAX_VALUE)) {
            val zoomed = GraphWindow.zoom(vp, scale, 5f, 5f, vertical = true)
            assertTrue("scale $scale inverted x", zoomed.right > zoomed.left)
            assertTrue("scale $scale inverted y", zoomed.top > zoomed.bottom)
        }
    }
}

class ViewportTest {

    @Test
    fun `padding widens a span by a fraction of its height`() {
        val padded = Viewport(0f, 1f, 0f, 10f).padded(0.1f)
        assertEquals(-1f, padded.bottom, 1e-4f)
        assertEquals(11f, padded.top, 1e-4f)
    }

    @Test
    fun `a flat trace still gets a drawable span`() {
        // Every sample identical — without this the graph would have zero height and the
        // trace would be a division by zero rather than a straight line.
        val flat = Viewport(0f, 1f, 5f, 5f).padded()
        assertTrue(flat.height > 0f)

        val atZero = Viewport(0f, 1f, 0f, 0f).padded()
        assertTrue(atZero.height > 0f)
    }
}

class AxisFormatTest {

    @Test
    fun `an ordinary span needs no prefix`() {
        assertEquals("1.50", AxisFormat.tick(1.5f, 2f))
        assertEquals("0.00", AxisFormat.tick(0f, 2f))
    }

    /** The case a real meter produced: open probes on the 10 MOhm range. */
    @Test
    fun `a huge span is scaled rather than printed in full`() {
        val label = AxisFormat.tick(15_166_957_568f, 22_140_880_384f)
        assertEquals("15.2G", label)
        assertTrue("labels must stay short, got '$label'", label.length <= 7)
    }

    @Test
    fun `a tiny span uses a small prefix`() {
        assertEquals("1.50m", AxisFormat.tick(0.0015f, 0.002f))
        // A 4 microvolt span steps by 1, so one decimal is the readable choice.
        assertEquals("2.0μ", AxisFormat.tick(0.000002f, 0.000004f))
    }

    /** Every tick on one axis shares a prefix, or the numbers cannot be compared by eye. */
    @Test
    fun `all ticks on an axis share one prefix`() {
        val span = 4000f
        val suffixes = (0..4).map { i ->
            AxisFormat.tick(span * i / 4f, span).dropWhile { it.isDigit() || it == '.' || it == '-' }
        }
        assertEquals(1, suffixes.distinct().size)
        assertEquals("k", suffixes.first())
    }

    @Test
    fun `a degenerate or infinite input does not produce garbage`() {
        assertEquals("—", AxisFormat.tick(Float.NaN, 1f))
        assertEquals("—", AxisFormat.tick(Float.POSITIVE_INFINITY, 1f))
        // A flat trace has zero span; it must still print the value it is flat at.
        assertEquals("0.50", AxisFormat.tick(0.5f, 0f))
    }
}
