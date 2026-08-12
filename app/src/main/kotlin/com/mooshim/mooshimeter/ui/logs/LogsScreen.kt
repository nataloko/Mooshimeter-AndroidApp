package com.mooshim.mooshimeter.ui.logs

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(
    viewModel: LogsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Logs on the meter") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text("←", style = MaterialTheme.typography.titleLarge)
                    }
                },
                actions = {
                    TextButton(
                        onClick = viewModel::poll,
                        enabled = state.supported && !state.polling,
                    ) {
                        Text(if (state.polling) "Reading…" else "Refresh")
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
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!state.connected) {
                Text("Not connected to this meter.", modifier = Modifier.padding(top = 16.dp))
                return@Column
            }

            RecordingCard(
                on = state.loggingOn,
                canLog = state.loggingStatus == 0,
                statusText = state.loggingStatusText,
                intervalSeconds = state.intervalSeconds,
                onToggle = viewModel::setLogging,
                onInterval = viewModel::setInterval,
            )

            state.message?.let {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        it,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.rows, key = { it.entry.index }) { row ->
                    LogCard(
                        row = row,
                        downloading = state.downloadingIndex == row.entry.index,
                        progress = state.progress,
                        onDownload = { viewModel.download(row) },
                        onCancel = viewModel::cancel,
                        onDelete = { viewModel.delete(row) },
                        onDiscard = { viewModel.discardLocal(row) },
                        onShare = {
                            // A content:// URI through FileProvider, because a file:// URI to
                            // another app has thrown FileUriExposedException since Android 7.
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.logs",
                                row.file,
                            )
                            context.startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "text/csv"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    },
                                    "Share ${row.file.name}",
                                ),
                            )
                        },
                    )
                }
            }
        }
    }
}

/**
 * Recording controls.
 *
 * They live here rather than on the meter screen because interval and files are one subject:
 * the interval is what decides how fast the card fills, and it is only ever interesting next to
 * what is already on it.
 */
@Composable
private fun RecordingCard(
    on: Boolean,
    canLog: Boolean,
    statusText: String,
    intervalSeconds: Int,
    onToggle: (Boolean) -> Unit,
    onInterval: (Int) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Record to the meter's card", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        // The meter says why it cannot log; repeat that rather than a dead switch.
                        if (canLog) "One sample every ${describeInterval(intervalSeconds)}"
                        else statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = on, onCheckedChange = onToggle, enabled = canLog)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (choice in INTERVAL_CHOICES) {
                    val selected = choice == intervalSeconds
                    TextButton(
                        onClick = { onInterval(choice) },
                        enabled = canLog && !selected,
                    ) {
                        Text(
                            describeInterval(choice),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }
        }
    }
}

private val INTERVAL_CHOICES = listOf(1, 5, 15, 60, 300)

private fun describeInterval(seconds: Int): String = when {
    seconds >= 3600 -> "${seconds / 3600} h"
    seconds >= 60 -> "${seconds / 60} min"
    else -> "$seconds s"
}

@Composable
private fun LogCard(
    row: LogRow,
    downloading: Boolean,
    progress: Float,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onDiscard: () -> Unit,
    onShare: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Log ${row.entry.index}", style = MaterialTheme.typography.titleMedium)
            Text(
                buildString {
                    append(formatBytes(row.entry.bytes.toLong()))
                    if (row.entry.endTimeUtc > 0) {
                        append("  ·  ended ").append(formatTime(row.entry.endTimeUtc))
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )

            when {
                downloading -> {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "${(progress * 100).toInt()}%  ·  ${formatBytes(row.bytesOnDisk)} of " +
                            formatBytes(row.entry.bytes.toLong()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                row.complete -> Text(
                    "Downloaded",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )

                row.partial -> Text(
                    "Part-downloaded: ${formatBytes(row.bytesOnDisk)}. Downloading again " +
                        "continues from here.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (downloading) {
                    Button(onClick = onCancel) { Text("Stop") }
                } else if (!row.complete) {
                    Button(onClick = onDownload) {
                        Text(if (row.partial) "Resume" else "Download")
                    }
                }
                if (row.complete) {
                    Button(onClick = onShare) { Text("Share") }
                }
                if (row.partial && !downloading) {
                    TextButton(onClick = onDiscard) { Text("Discard") }
                }
                TextButton(onClick = onDelete, enabled = !downloading) {
                    Text("Delete from meter")
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024f * 1024f))
    bytes >= 1024 -> "%.1f kB".format(bytes / 1024f)
    else -> "$bytes B"
}

private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

private fun formatTime(utcSeconds: Int): String =
    timeFormat.format(Date(utcSeconds.toLong() * 1000L))
