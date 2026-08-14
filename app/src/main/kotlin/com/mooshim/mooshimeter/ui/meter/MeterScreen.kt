package com.mooshim.mooshimeter.ui.meter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mooshim.meter.device.Channel
import com.mooshim.meter.device.MathMode
import com.mooshim.meter.device.MeterState
import com.mooshim.mooshimeter.ui.KeepScreenOn
import com.mooshim.mooshimeter.ui.theme.Channel1Color
import com.mooshim.mooshimeter.ui.theme.Channel2Color

/**
 * The meter screen.
 *
 * Reproduces the proportions of the old `activity_meter.xml`: per channel a row of
 * [input | range], a large value readout, then [ZERO | READOUT]; below that the math row, the
 * rate and depth row, and the logging and graph row.
 *
 * The old app labelled the readout button "SOUND", which named the wrong thing: the app has two
 * sounds and this button controls only one of them. The continuity buzzer is the other, and it
 * is not switched here at all. "READOUT" says what it does — speak the value aloud — and leaves
 * "sound" to mean the app as a whole, which is what the mute in the bar governs.
 *
 * There is no ⋮ menu and no per-meter preferences screen. The old app's two entries there were
 * reboot and shipping mode, and neither is offered: the firmware we can test against stores the
 * `REBOOT` choice and acts on none of it (AGENTS.md), so both were buttons that did nothing
 * while telling the user they had worked. Everything else is either on this screen or global.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeterScreen(
    viewModel: MeterViewModel,
    onBack: () -> Unit,
    onOpenGraph: () -> Unit,
    onOpenConsole: () -> Unit,
    onOpenLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val disconnected by viewModel.disconnected.collectAsStateWithLifecycle()
    val muted by viewModel.muted.collectAsStateWithLifecycle()

    if (disconnected) {
        DisconnectedNotice(onBack, modifier)
        return
    }

    KeepScreenOn()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(state.name.ifEmpty { "Mooshimeter" })
                        Text(
                            "  %.2fV".format(state.batteryVolts),
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                },
                actions = {
                    // The mute belongs in the bar, not in settings: the tone plays through the
                    // media stream, so this is the only control that silences it, and it has to
                    // be one tap away while it is sounding.
                    IconButton(onClick = viewModel::toggleMute) {
                        Text(
                            if (muted) "🔇" else "🔊",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.semantics {
                                contentDescription = if (muted) "Muted. Turn sound on" else "Mute"
                            },
                        )
                    }
                    IconButton(onClick = onOpenConsole) {
                        Text("{}", style = MaterialTheme.typography.titleMedium)
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ChannelBlock(Channel.CH1, Channel1Color, state, viewModel, Modifier.weight(1f))
            HorizontalDivider()
            ChannelBlock(Channel.CH2, Channel2Color, state, viewModel, Modifier.weight(1f))
            HorizontalDivider()
            MathRow(state, viewModel)
            SamplingRow(state, viewModel)
            LoggingRow(state, viewModel, onOpenGraph, onOpenLogs)
        }
    }
}

@Composable
private fun ChannelBlock(
    channel: Channel,
    color: Color,
    state: MeterState,
    viewModel: MeterViewModel,
    modifier: Modifier = Modifier,
) {
    val inputs = state.inputs[channel].orEmpty()
    val ranges = state.ranges[channel].orEmpty()
    val selectedInput = state.selectedInput[channel] ?: 0
    val selectedRange = state.selectedRange[channel] ?: 0
    val offset = state.offsets[channel] ?: 0f
    val speechOn by viewModel.speechOn.collectAsStateWithLifecycle()
    val speaking = speechOn[channel] == true
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val autoRange = prefs.autoRange[channel] != false

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MenuButton(
                label = inputs.getOrNull(selectedInput)?.name ?: "—",
                options = inputs.map { it.name },
                onSelect = { viewModel.setInput(channel, it) },
                modifier = Modifier.weight(2f),
            )
            // "AUTORANGE" is prepended at index 0, so choice 0 means auto and every other
            // choice is a fixed range (legacy-app DeviceActivity.java:420-433).
            MenuButton(
                label = when {
                    autoRange -> "AUTO " + (ranges.getOrNull(selectedRange)?.label ?: "")
                    else -> ranges.getOrNull(selectedRange)?.label ?: "—"
                },
                options = listOf("AUTORANGE") + ranges.map { it.label },
                onSelect = { choice ->
                    viewModel.setAutoRange(channel, choice == 0)
                    if (choice > 0) viewModel.setRange(channel, choice - 1)
                },
                modifier = Modifier.weight(1f),
            )
        }

        // The reading. Monospace so digits do not shift as the value changes, and the leading
        // space MeterReading emits for non-negative values keeps the sign column steady.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = state.reading(channel).toString(),
                color = color,
                fontSize = 44.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Button(
                onClick = { viewModel.toggleZero(channel) },
                modifier = Modifier.weight(1f),
                colors = if (offset != 0f) {
                    ButtonDefaults.buttonColors()
                } else {
                    ButtonDefaults.filledTonalButtonColors()
                },
            ) {
                Text(if (offset != 0f) "ZEROED" else "ZERO", maxLines = 1)
            }
            // Speech is mutually exclusive across channels, so turning this on turns the other
            // off — two readings spoken at once are unintelligible.
            Button(
                onClick = { viewModel.toggleSpeech(channel) },
                modifier = Modifier.weight(1f),
                colors = if (speaking) {
                    ButtonDefaults.buttonColors()
                } else {
                    ButtonDefaults.filledTonalButtonColors()
                },
            ) {
                Text(if (speaking) "READOUT: ON" else "READOUT: OFF", maxLines = 1)
            }
        }
    }
}

@Composable
private fun MathRow(state: MeterState, viewModel: MeterViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            state.reading(Channel.MATH).toString(),
            modifier = Modifier.weight(1f),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
        )
        MenuButton(
            label = state.mathMode.displayName,
            options = MathMode.entries.map { it.displayName },
            onSelect = { viewModel.setMathMode(MathMode.entries[it]) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SamplingRow(state: MeterState, viewModel: MeterViewModel) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MenuButton(
            label = prefix(prefs.autoRate) +
                "${state.sampleRates.getOrNull(state.sampleRateIndex) ?: "—"} Hz",
            options = listOf(AUTO) + state.sampleRates.map { "$it Hz" },
            onSelect = { choice ->
                viewModel.setAutoRate(choice == 0)
                if (choice > 0) viewModel.setSampleRate(choice - 1)
            },
            modifier = Modifier.weight(1f),
        )
        MenuButton(
            label = prefix(prefs.autoDepth) +
                "${state.bufferDepths.getOrNull(state.bufferDepthIndex) ?: "—"} smpl",
            options = listOf(AUTO) + state.bufferDepths.map { "$it smpl" },
            onSelect = { choice ->
                viewModel.setAutoDepth(choice == 0)
                if (choice > 0) viewModel.setBufferDepth(choice - 1)
            },
            modifier = Modifier.weight(1f),
        )
    }
}

private const val AUTO = "AUTO"

private fun prefix(auto: Boolean) = if (auto) "AUTO " else ""

@Composable
private fun LoggingRow(
    state: MeterState,
    viewModel: MeterViewModel,
    onOpenGraph: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    // The meter reports why logging is unavailable; surface that instead of a dead button.
    val loggable = state.loggingStatus == 0
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Button(
            onClick = { viewModel.setLogging(!state.loggingOn) },
            enabled = loggable,
            modifier = Modifier.weight(1f),
        ) {
            // "LOG:", not "Logging:" — this row carries three buttons, and the longer word is
            // clipped at a third of the width on a phone.
            Text(
                if (loggable) {
                    "LOG: ${if (state.loggingOn) "ON" else "OFF"}"
                } else {
                    viewModel.loggingStatusMessage(state.loggingStatus)
                },
                maxLines = 1,
            )
        }
        Button(onClick = onOpenLogs, modifier = Modifier.weight(1f)) {
            Text("FILES", maxLines = 1)
        }
        Button(onClick = onOpenGraph, modifier = Modifier.weight(1f)) {
            Text("GRAPH", maxLines = 1)
        }
    }
}

/** A button that opens a menu of choices, replacing the old app's PopupMenu. */
@Composable
private fun MenuButton(
    label: String,
    options: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        Button(
            onClick = { expanded = true },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            enabled = options.isNotEmpty(),
            colors = ButtonDefaults.filledTonalButtonColors(),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(label, maxLines = 1, style = MaterialTheme.typography.labelLarge)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEachIndexed { index, option ->
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = {
                        expanded = false
                        onSelect(index)
                    },
                )
            }
        }
    }
}

@Composable
private fun DisconnectedNotice(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // A Surface, not a Box with a background modifier. The modifier paints the surface colour
    // but does not set the content colour to match, so the text below was drawing in the
    // default near-black on a near-black background.
    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 32.dp),
            ) {
                // Says so plainly, rather than the old app's null-check-and-go-back.
                Text(
                    "Meter disconnected",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Button(onClick = onBack, modifier = Modifier.padding(top = 12.dp)) {
                    Text("Back to scan")
                }
            }
        }
    }
}
