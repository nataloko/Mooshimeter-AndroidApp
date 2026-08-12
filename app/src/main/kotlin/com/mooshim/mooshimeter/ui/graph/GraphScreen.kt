package com.mooshim.mooshimeter.ui.graph

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mooshim.meter.model.ChannelDisplayMode
import com.mooshim.meter.model.GraphChannel
import com.mooshim.meter.model.GraphSeries
import com.mooshim.meter.model.GraphWindow
import com.mooshim.meter.model.Viewport
import com.mooshim.mooshimeter.ui.KeepScreenOn
import com.mooshim.mooshimeter.ui.theme.Channel1Color
import com.mooshim.mooshimeter.ui.theme.Channel2Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The graph.
 *
 * One `Canvas` drawing both traces, with a reserved gutter each side for the two y axes. The
 * Java stacked two full `LineChartView`s and then hand-inset their content rects so they would
 * not draw over each other's axes (legacy-app GraphingActivity.java:576-580); with one Canvas
 * the gutters are simply where they are.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTextApi::class)
@Composable
fun GraphScreen(
    viewModel: GraphViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val textMeasurer = rememberTextMeasurer()
    val snackbars = remember { SnackbarHostState() }
    val gutterPx = with(LocalDensity.current) { GUTTER.toPx() }

    if (state.disconnected) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Meter disconnected")
        }
        return
    }

    KeepScreenOn()

    LaunchedEffect(state.panZoomHintPending) {
        if (!state.panZoomHintPending) return@LaunchedEffect
        // Await the snackbar before clearing the flag. Clearing it first changes this effect's
        // key, which restarts the effect and cancels the very showSnackbar it was about to run.
        snackbars.showSnackbar(
            "Drag and pinch the left half to adjust CH1, the right half for CH2",
        )
        viewModel.onHintShown()
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Graph") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Text("←", style = MaterialTheme.typography.titleLarge) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    // A DrawScope is not clipped to its layout bounds. Without this, a trace
                    // panned off the top or bottom keeps drawing straight over the controls.
                    .clipToBounds()
                    .pointerInput(state.xyMode) {
                        if (state.xyMode) return@pointerInput
                        awaitEachGesture {
                            // Ownership is fixed here, at the first touch, and deliberately not
                            // re-evaluated: dragging across the midline keeps adjusting the
                            // channel you started on.
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val owner = GraphWindow.ownerOf(down.position.x, size.width.toFloat())

                            var lastCentroid = down.position
                            var lastSpread = 0f

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                val centroid = pressed
                                    .fold(Offset.Zero) { acc, c -> acc + c.position } / pressed.size.toFloat()

                                if (pressed.size > 1) {
                                    val spread = pressed
                                        .map { (it.position - centroid).getDistance() }
                                        .average().toFloat()
                                    if (lastSpread > 0f && spread > 0f) {
                                        viewModel.onZoom(
                                            owner = owner,
                                            scale = spread / lastSpread,
                                            focusXData = viewModel.xViewport.toDataX(
                                                centroid.x, size.width.toFloat(), gutterPx,
                                            ),
                                            focusYData = viewModel.yViewport(owner).toDataY(
                                                centroid.y, size.height.toFloat(),
                                            ),
                                        )
                                    }
                                    lastSpread = spread
                                } else {
                                    // A pinch that lifts back to one finger must not be read as
                                    // a huge jump from wherever the centroid was.
                                    lastSpread = 0f
                                    val delta = centroid - lastCentroid
                                    val plotWidth = max(1f, size.width - 2 * gutterPx)
                                    viewModel.onDrag(
                                        owner = owner,
                                        dxData = -delta.x / plotWidth * viewModel.xViewport.width,
                                        dyData = delta.y / max(1f, size.height.toFloat()) *
                                            viewModel.yViewport(owner).height,
                                    )
                                }

                                lastCentroid = centroid
                                pressed.forEach { it.consume() }
                            }
                        }
                    },
            ) {
                // Reading `revision` here is what subscribes this draw to new data.
                @Suppress("UNUSED_EXPRESSION")
                state.revision

                if (state.xyMode) {
                    drawXy(viewModel, textMeasurer, gutterPx, state)
                } else {
                    drawTimeSeries(viewModel, textMeasurer, gutterPx, state)
                }
            }

            GraphControls(state, viewModel)
        }
    }
}

// ---- Drawing ----

@OptIn(ExperimentalTextApi::class)
private fun DrawScope.drawTimeSeries(
    viewModel: GraphViewModel,
    textMeasurer: TextMeasurer,
    gutterPx: Float,
    state: GraphUiState,
) {
    val plotLeft = gutterPx
    val plotRight = size.width - gutterPx
    val plotWidth = max(1f, plotRight - plotLeft)
    val x = viewModel.xViewport

    drawGrid(plotLeft, plotRight)

    for ((channel, color) in listOf(
        GraphChannel.CH1 to Channel1Color,
        GraphChannel.CH2 to Channel2Color,
    )) {
        if (state.mode(channel) == ChannelDisplayMode.OFF) continue
        val series = viewModel.series[channel] ?: continue
        val y = viewModel.yViewport(channel)

        drawTrace(series, x, y, color, plotLeft, plotWidth)
        drawYAxis(
            textMeasurer = textMeasurer,
            viewport = y,
            color = color,
            units = state.units[channel].orEmpty(),
            onLeft = channel == GraphChannel.CH1,
            gutterPx = gutterPx,
        )
    }

    // Time axis: the window width is the useful number, not absolute seconds since connect.
    drawText(
        textMeasurer = textMeasurer,
        text = "%.2f s window".format(x.width),
        topLeft = Offset(plotLeft + 8f, size.height - 34f),
        style = TextStyle(fontSize = 10.sp, color = Color.Gray),
    )
}

private fun DrawScope.drawGrid(plotLeft: Float, plotRight: Float) {
    val grid = Color.Gray.copy(alpha = 0.25f)
    for (i in 0..GRID_ROWS) {
        val y = size.height * i / GRID_ROWS
        drawLine(grid, Offset(plotLeft, y), Offset(plotRight, y), strokeWidth = 1f)
    }
    for (i in 0..GRID_COLUMNS) {
        val x = plotLeft + (plotRight - plotLeft) * i / GRID_COLUMNS
        drawLine(grid, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
    }
}

private fun DrawScope.drawTrace(
    series: GraphSeries,
    x: Viewport,
    y: Viewport,
    color: Color,
    plotLeft: Float,
    plotWidth: Float,
) {
    if (series.size < 2 || y.height <= 0f || x.width <= 0f) return

    val from = (series.firstIndexAtOrAfter(x.left) - 1).coerceAtLeast(0)
    // One vertex per half pixel is already more detail than the display can show; without this
    // a zoomed-out view would build a Path with 10,000 segments every frame.
    val visible = series.size - from
    val step = max(1, (visible / (2 * plotWidth).toInt().coerceAtLeast(1)))

    val path = Path()
    var started = false
    var i = from
    while (i < series.size) {
        val px = plotLeft + (series.x(i) - x.left) / x.width * plotWidth
        val py = size.height - (series.y(i) - y.bottom) / y.height * size.height
        if (started) path.lineTo(px, py) else { path.moveTo(px, py); started = true }
        if (series.x(i) > x.right) break
        i += step
    }
    drawPath(path, color, style = Stroke(width = 3f))
}

@OptIn(ExperimentalTextApi::class)
private fun DrawScope.drawYAxis(
    textMeasurer: TextMeasurer,
    viewport: Viewport,
    color: Color,
    units: String,
    onLeft: Boolean,
    gutterPx: Float,
) {
    for (i in 0..GRID_ROWS) {
        val fraction = i.toFloat() / GRID_ROWS
        val value = viewport.top - viewport.height * fraction
        val label = formatAxisValue(value, viewport.height) + units
        val measured = textMeasurer.measure(label, TextStyle(fontSize = 10.sp))
        val yPos = (size.height * fraction - measured.size.height / 2f)
            .coerceIn(0f, size.height - measured.size.height)
        val xPos = if (onLeft) 0f else size.width - measured.size.width

        drawText(
            textLayoutResult = measured,
            color = color,
            topLeft = Offset(xPos, yPos),
        )
    }
}

@OptIn(ExperimentalTextApi::class)
private fun DrawScope.drawXy(
    viewModel: GraphViewModel,
    textMeasurer: TextMeasurer,
    gutterPx: Float,
    state: GraphUiState,
) {
    val plotLeft = gutterPx
    val plotRight = size.width - gutterPx
    drawGrid(plotLeft, plotRight)

    val (points, box) = viewModel.xyPoints() ?: return
    if (points.size < 2 || box.width <= 0f || box.height <= 0f) return

    val path = Path()
    points.forEachIndexed { index, (cx, cy) ->
        val px = plotLeft + (cx - box.left) / box.width * (plotRight - plotLeft)
        val py = size.height - (cy - box.bottom) / box.height * size.height
        if (index == 0) path.moveTo(px, py) else path.lineTo(px, py)
    }
    drawPath(path, Channel1Color, style = Stroke(width = 3f))

    drawText(
        textMeasurer = textMeasurer,
        text = "x: ${state.labels[GraphChannel.CH1].orEmpty()}   " +
            "y: ${state.labels[GraphChannel.CH2].orEmpty()}",
        topLeft = Offset(plotLeft + 8f, 8f),
        style = TextStyle(fontSize = 10.sp, color = Color.Gray),
    )
}

/** Enough decimal places to distinguish neighbouring gridlines, and no more. */
private fun formatAxisValue(value: Float, span: Float): String {
    val step = span / GRID_ROWS
    val decimals = when {
        step >= 10f -> 0
        step >= 1f -> 1
        step >= 0.1f -> 2
        step >= 0.01f -> 3
        else -> 4
    }
    // Avoid rendering "-0.00".
    val shown = if (abs(value) < step / 1000f) 0f else value
    return "%.${decimals}f".format(shown)
}

// ---- Controls ----

@Composable
private fun GraphControls(state: GraphUiState, viewModel: GraphViewModel) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((channel, color) in listOf(
                GraphChannel.CH1 to Channel1Color,
                GraphChannel.CH2 to Channel2Color,
            )) {
                val mode = state.mode(channel)
                Button(
                    onClick = { viewModel.setMode(channel, mode.next()) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.filledTonalButtonColors(contentColor = color),
                ) {
                    Text("${channel.name}: $mode", maxLines = 1)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Toggle("PLAY", "PAUSE", state.playing, Modifier.weight(1f)) {
                viewModel.setPlaying(!state.playing)
            }
            Toggle("LIVE", "SCROLLED", state.autoScroll, Modifier.weight(1f)) {
                if (state.autoScroll) viewModel.setAutoScroll(false) else viewModel.jumpToLive()
            }
            Toggle("XY", "TIME", state.xyMode, Modifier.weight(1f)) {
                viewModel.setXyMode(!state.xyMode)
            }
            Button(onClick = { viewModel.clear() }, modifier = Modifier.weight(1f)) {
                Text("CLEAR", maxLines = 1)
            }
        }
    }
}

@Composable
private fun Toggle(
    onLabel: String,
    offLabel: String,
    on: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        colors = if (on) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
    ) {
        Text(if (on) onLabel else offLabel, maxLines = 1)
    }
}

private fun ChannelDisplayMode.next(): ChannelDisplayMode = when (this) {
    ChannelDisplayMode.AUTO -> ChannelDisplayMode.MANUAL
    ChannelDisplayMode.MANUAL -> ChannelDisplayMode.OFF
    ChannelDisplayMode.OFF -> ChannelDisplayMode.AUTO
}

// ---- Pixel/data mapping ----

private fun Viewport.toDataX(px: Float, widthPx: Float, gutterPx: Float): Float {
    val plotWidth = max(1f, widthPx - 2 * gutterPx)
    return left + (px - gutterPx) / plotWidth * width
}

private fun Viewport.toDataY(py: Float, heightPx: Float): Float =
    bottom + (heightPx - py) / max(1f, heightPx) * height

private val GUTTER = 44.dp
private const val GRID_ROWS = 4
private const val GRID_COLUMNS = 5
