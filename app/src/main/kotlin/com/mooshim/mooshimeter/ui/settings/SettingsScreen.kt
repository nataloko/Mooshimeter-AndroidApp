package com.mooshim.mooshimeter.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mooshim.mooshimeter.prefs.GlobalPreferences

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    preferences: GlobalPreferences,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prefs by preferences.state.collectAsStateWithLifecycle()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text("←", style = MaterialTheme.typography.titleLarge)
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets),
        ) {
            SettingRow(
                title = "Temperature in Fahrenheit",
                subtitle = "Applies to temperature inputs and the thermocouple readout",
                checked = prefs.useFahrenheit,
                onChange = preferences::setUseFahrenheit,
            )
            HorizontalDivider()
            SettingRow(
                title = "Mute",
                subtitle = "Silences the continuity tone and the spoken readout. On by default: " +
                    "the tone plays at media volume, which the phone's silent mode does not stop.",
                checked = prefs.muted,
                onChange = preferences::setMuted,
            )
            HorizontalDivider()
            SettingRow(
                title = "Vibrate instead of beep",
                subtitle = "Continuity alerts buzz the phone rather than sounding a tone",
                checked = prefs.vibrationAlert,
                onChange = preferences::setVibrationAlert,
            )
            HorizontalDivider()
            SettingRow(
                title = "Show the simulated meter",
                subtitle = "A meter that exists only in software, for trying the app without hardware",
                checked = prefs.showSimulatedMeter,
                onChange = preferences::setShowSimulatedMeter,
            )
            HorizontalDivider()
            SettingRow(
                title = "Show all Bluetooth LE devices",
                subtitle = "Diagnostic: lists everything in range, not just Mooshimeters. " +
                    "Use it if a meter is switched on but never appears.",
                checked = prefs.showAllBleDevices,
                onChange = preferences::setShowAllBleDevices,
            )
        }
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
