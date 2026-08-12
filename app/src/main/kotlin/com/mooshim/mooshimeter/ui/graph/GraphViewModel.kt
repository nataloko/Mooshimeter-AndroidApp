package com.mooshim.mooshimeter.ui.graph

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mooshim.meter.device.Channel
import com.mooshim.meter.model.ChannelDisplayMode
import com.mooshim.meter.model.GraphChannel
import com.mooshim.meter.model.GraphDefaults
import com.mooshim.meter.model.GraphSeries
import com.mooshim.meter.model.GraphWindow
import com.mooshim.meter.model.Viewport
import com.mooshim.mooshimeter.device.MeterRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class GraphUiState(
    /** Bumped whenever the traces or viewports change, to drive a repaint. */
    val revision: Int = 0,
    val modes: Map<GraphChannel, ChannelDisplayMode> = mapOf(
        GraphChannel.CH1 to ChannelDisplayMode.AUTO,
        GraphChannel.CH2 to ChannelDisplayMode.AUTO,
    ),
    val playing: Boolean = true,
    val xyMode: Boolean = false,
    val autoScroll: Boolean = true,
    val labels: Map<GraphChannel, String> = emptyMap(),
    val units: Map<GraphChannel, String> = emptyMap(),
    val panZoomHintPending: Boolean = false,
    val disconnected: Boolean = false,
) {
    fun mode(channel: GraphChannel): ChannelDisplayMode =
        modes[channel] ?: ChannelDisplayMode.AUTO
}

/**
 * Owns the traces and the viewports.
 *
 * The series are read directly by the Canvas rather than carried in [GraphUiState]: at 10,000
 * points a channel, copying them into an immutable snapshot every frame would cost far more
 * than the drawing. [GraphUiState.revision] is what tells Compose something changed.
 */
class GraphViewModel(
    private val address: String,
    repository: MeterRepository,
) : ViewModel() {

    private val session = repository.session(address)

    val series: Map<GraphChannel, GraphSeries> = mapOf(
        GraphChannel.CH1 to GraphSeries(),
        GraphChannel.CH2 to GraphSeries(),
    )

    private val _state = MutableStateFlow(GraphUiState(disconnected = session == null))
    val state: StateFlow<GraphUiState> = _state.asStateFlow()

    /** Shared time axis. */
    var xViewport = Viewport(0f, 1f, 0f, 1f)
        private set

    private val yViewports = mutableMapOf(
        GraphChannel.CH1 to Viewport(0f, 1f, -1f, 1f),
        GraphChannel.CH2 to Viewport(0f, 1f, -1f, 1f),
    )

    private var startNanos = 0L
    private var windowSeconds = 1f

    init {
        session?.meter?.let { meter -> follow(meter) }
    }

    private fun follow(meter: com.mooshim.meter.device.Mooshimeter) {
        startNanos = System.nanoTime()

        viewModelScope.launch { meter.setStreaming(true) }

        viewModelScope.launch {
            meter.samples.collect { (channel, reading) ->
                if (!_state.value.playing) return@collect
                val target = when (channel) {
                    Channel.CH1 -> GraphChannel.CH1
                    Channel.CH2 -> GraphChannel.CH2
                    Channel.MATH -> return@collect
                }
                val t = (System.nanoTime() - startNanos) / 1e9f
                series[target]?.add(t, reading.value)
                // Autoscroll is keyed off CH2 "to alleviate buffer mode flashing"
                // (legacy-app GraphingActivity.java:509-510): CH1 and CH2 arrive as separate
                // packets, so advancing on whichever came last makes the window jitter.
                if (target == GraphChannel.CH2) advance()
            }
        }

        viewModelScope.launch {
            meter.state.collect { meterState ->
                windowSeconds = GraphWindow.widthSeconds(
                    bufferDepth = meterState.bufferDepths
                        .getOrNull(meterState.bufferDepthIndex)?.toIntOrNull() ?: 1,
                    sampleRateHz = meterState.sampleRates
                        .getOrNull(meterState.sampleRateIndex)?.toIntOrNull() ?: 125,
                    bufferMode = false,
                )
                _state.value = _state.value.copy(
                    labels = mapOf(
                        GraphChannel.CH1 to (meterState.inputs[Channel.CH1]
                            ?.getOrNull(meterState.selectedInput[Channel.CH1] ?: 0)?.name ?: "CH1"),
                        GraphChannel.CH2 to (meterState.inputs[Channel.CH2]
                            ?.getOrNull(meterState.selectedInput[Channel.CH2] ?: 0)?.name ?: "CH2"),
                    ),
                    // The Java compared the whole String[] to "K" here
                    // (GraphingActivity.java:239), so a Kelvin channel was always labelled "K"
                    // no matter what the temperature preference said.
                    units = mapOf(
                        GraphChannel.CH1 to meterState.reading(Channel.CH1).units,
                        GraphChannel.CH2 to meterState.reading(Channel.CH2).units,
                    ),
                )
            }
        }
    }

    fun yViewport(channel: GraphChannel): Viewport =
        yViewports[channel] ?: Viewport(0f, 1f, -1f, 1f)

    // ---- Frame maintenance ----

    /** Slides the window to the newest data and refits any AUTO axis. */
    private fun advance() {
        val latest = series[GraphChannel.CH2]?.latestX ?: return

        if (_state.value.autoScroll) {
            xViewport = xViewport.copy(right = latest, left = latest - windowSeconds)
        }

        for (channel in GraphChannel.entries) {
            if (_state.value.mode(channel) != ChannelDisplayMode.AUTO) continue
            val fitted = series[channel]?.yBounds(xViewport.left, xViewport.right) ?: continue
            yViewports[channel] = fitted.padded()
        }

        _state.value = _state.value.copy(revision = _state.value.revision + 1)
    }

    private fun repaint() {
        _state.value = _state.value.copy(revision = _state.value.revision + 1)
    }

    // ---- Gestures ----

    /**
     * Applies a drag. x pans both traces; y pans only [owner], and only in MANUAL mode.
     *
     * Panning horizontally turns autoscroll off, otherwise the next sample would yank the
     * window straight back to the live edge.
     */
    fun onDrag(owner: GraphChannel, dxData: Float, dyData: Float) {
        if (dxData != 0f) {
            if (_state.value.autoScroll) _state.value = _state.value.copy(autoScroll = false)
            xViewport = GraphWindow.panX(xViewport, dxData)
            // The other channel shares the time axis, so both must refit.
            refitAuto()
        }
        val mode = _state.value.mode(owner)
        yViewports[owner] = GraphWindow.panY(yViewport(owner), dyData, mode)
        repaint()
    }

    /** Applies a pinch. The non-owning channel's y axis is never touched. */
    fun onZoom(owner: GraphChannel, scale: Float, focusXData: Float, focusYData: Float) {
        if (_state.value.autoScroll) _state.value = _state.value.copy(autoScroll = false)

        val zoomed = GraphWindow.zoom(xViewport, scale, focusXData, focusYData, vertical = false)
        xViewport = zoomed

        if (_state.value.mode(owner) == ChannelDisplayMode.MANUAL) {
            yViewports[owner] = GraphWindow.zoom(
                yViewport(owner), scale, focusXData, focusYData, vertical = true,
            )
        }
        refitAuto()
        repaint()
    }

    private fun refitAuto() {
        for (channel in GraphChannel.entries) {
            if (_state.value.mode(channel) != ChannelDisplayMode.AUTO) continue
            series[channel]?.yBounds(xViewport.left, xViewport.right)?.let {
                yViewports[channel] = it.padded()
            }
        }
    }

    // ---- Controls ----

    fun setMode(channel: GraphChannel, mode: ChannelDisplayMode) {
        _state.value = _state.value.copy(
            modes = _state.value.modes + (channel to mode),
            // The Java showed this as a Toast the first time a channel left AUTO
            // (GraphingActivity.java:346-356); the rule is not discoverable otherwise.
            panZoomHintPending = mode != ChannelDisplayMode.AUTO && !hintShown,
        )
        if (mode == ChannelDisplayMode.AUTO) refitAuto()
        repaint()
    }

    private var hintShown = false

    fun onHintShown() {
        hintShown = true
        _state.value = _state.value.copy(panZoomHintPending = false)
    }

    fun setPlaying(playing: Boolean) {
        _state.value = _state.value.copy(playing = playing)
        session?.let { s -> viewModelScope.launch { s.meter.setStreaming(playing) } }
    }

    fun setXyMode(on: Boolean) {
        _state.value = _state.value.copy(xyMode = on)
        repaint()
    }

    fun setAutoScroll(on: Boolean) {
        _state.value = _state.value.copy(autoScroll = on)
        if (on) advance() else repaint()
    }

    fun jumpToLive() {
        _state.value = _state.value.copy(autoScroll = true)
        advance()
    }

    fun clear() {
        series.values.forEach { it.clear() }
        startNanos = System.nanoTime()
        repaint()
    }

    /**
     * XY mode plots CH1 against CH2 over the most recent points.
     *
     * Returns the paired points and the viewport that fits them, or null when the two traces
     * have nothing in common yet. Ported from GraphingActivity.java:492-507.
     */
    fun xyPoints(): Pair<List<Pair<Float, Float>>, Viewport>? {
        val ch1 = series[GraphChannel.CH1] ?: return null
        val ch2 = series[GraphChannel.CH2] ?: return null
        val count = minOf(ch1.size, ch2.size)
        if (count == 0) return null

        val from = maxOf(0, count - GraphDefaults.POINTS_ON_SCREEN)
        val points = (from until count).map { ch1.y(it) to ch2.y(it) }

        val xs = points.map { it.first }
        val ys = points.map { it.second }
        val box = Viewport(xs.min(), xs.max(), ys.min(), ys.max())
        // Pad both axes; a steady DC point would otherwise be a zero-area viewport.
        val vertical = box.padded()
        val horizontal = Viewport(box.bottom, box.top, box.left, box.right).padded()
        return points to Viewport(
            left = horizontal.bottom,
            right = horizontal.top,
            bottom = vertical.bottom,
            top = vertical.top,
        )
    }
}
