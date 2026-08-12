package com.mooshim.mooshimeter.ui.scan

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mooshim.mooshimeter.device.DiscoveredMeter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanScreen(
    viewModel: ScanViewModel,
    onMeterOpened: (String) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // minSdk 31, so this is the only permission path: no ACCESS_FINE_LOCATION, because
    // BLUETOOTH_SCAN is declared with neverForLocation.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        // Only the Bluetooth grants decide whether scanning is possible.
        viewModel.onPermissionResult(
            granted.filterKeys { it != Manifest.permission.POST_NOTIFICATIONS }
                .all { it.value },
        )
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Mooshimeter") },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Text("⚙", style = MaterialTheme.typography.titleLarge)
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Weighted, so a long status wraps instead of sliding under the button.
                Text(
                    state.status,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(
                    onClick = {
                        if (state.needsPermission) {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.BLUETOOTH_SCAN,
                                    Manifest.permission.BLUETOOTH_CONNECT,
                                    // Not required to connect — without it the foreground
                                    // service still runs, its notification just stays hidden.
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ),
                            )
                        } else {
                            viewModel.toggleScan()
                        }
                    },
                ) {
                    Text(
                        when {
                            state.needsPermission -> "Grant permission"
                            state.scanning -> "Stop"
                            else -> "Scan"
                        },
                    )
                }
            }

            state.error?.let {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        it,
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.meters, key = { it.address }) { meter ->
                    MeterTile(
                        meter = meter,
                        connecting = state.connecting == meter.address,
                        connected = state.connected.contains(meter.address),
                        onClick = {
                            viewModel.connect(meter) { onMeterOpened(meter.address) }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MeterTile(
    meter: DiscoveredMeter,
    connecting: Boolean,
    connected: Boolean,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = meter.supported && !connecting, onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (connected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(meter.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    buildString {
                        append(meter.address)
                        meter.buildTime?.let { append("  ·  build ").append(formatBuildTime(it)) }
                        meter.rssi?.let { append("  ·  ").append(it).append(" dBm") }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                unsupportedReason(meter)?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            when {
                connecting -> CircularProgressIndicator(modifier = Modifier.size(24.dp))
                connected -> Text(
                    "●",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

/** Why a tile cannot be tapped, or null if it can. */
private fun unsupportedReason(meter: DiscoveredMeter): String? = when {
    meter.supported -> null
    !meter.isMeter -> "Not a Mooshimeter — listed because the diagnostic scan is on"
    meter.oadMode -> "In firmware-update mode; power it off and on again"
    else -> "Firmware predates Feb 2016 — not supported by this app"
}

private val buildTimeFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

private fun formatBuildTime(utcSeconds: Int): String =
    buildTimeFormat.format(Date(utcSeconds.toLong() * 1000L))
