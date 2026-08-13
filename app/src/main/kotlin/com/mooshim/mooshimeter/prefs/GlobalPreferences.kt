package com.mooshim.mooshimeter.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** App-wide settings. Ported from the SharedPreferences block at legacy-app Util.java:493-532. */
data class GlobalPrefs(
    val useFahrenheit: Boolean = false,
    val vibrationAlert: Boolean = false,
    val showSimulatedMeter: Boolean = true,
    val showAllBleDevices: Boolean = false,
    /**
     * Master mute over everything the app plays, and on by default.
     *
     * On by default because the continuity tone plays through the media stream, which the
     * ringer switch does not silence: an app that can make noise the phone's own silent mode
     * cannot stop should not start out able to. Turning the spoken readout on clears it, so the
     * default costs a tap rather than leaving a dead button (see MeterViewModel.toggleSpeech).
     */
    val muted: Boolean = true,
)

private val Context.globalDataStore: DataStore<Preferences> by preferencesDataStore(name = "global")

/**
 * Global preferences, exposed as a [StateFlow] so callers can read `.value` without suspending.
 *
 * That matters because `applyAutorange` consults the auto-range flags on every sample
 * (legacy-app MooshimeterDevice.java:634); suspending there would put a DataStore read on the
 * sample path.
 *
 * `BROADCAST_INTENTS` is deliberately not carried over — the SAMPLE_INTENT broadcast is out of
 * scope for this rewrite.
 */
class GlobalPreferences(private val context: Context, private val scope: CoroutineScope) {

    val state: StateFlow<GlobalPrefs> = context.globalDataStore.data
        .map { prefs ->
            GlobalPrefs(
                useFahrenheit = prefs[USE_FAHRENHEIT] ?: false,
                vibrationAlert = prefs[VIBRATION_ALERT] ?: false,
                showSimulatedMeter = prefs[SHOW_SIMULATED_METER] ?: true,
                showAllBleDevices = prefs[SHOW_ALL_BLE_DEVICES] ?: false,
                muted = prefs[MUTED] ?: true,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, GlobalPrefs())

    fun setUseFahrenheit(value: Boolean) = put(USE_FAHRENHEIT, value)
    fun setVibrationAlert(value: Boolean) = put(VIBRATION_ALERT, value)
    fun setShowSimulatedMeter(value: Boolean) = put(SHOW_SIMULATED_METER, value)
    fun setShowAllBleDevices(value: Boolean) = put(SHOW_ALL_BLE_DEVICES, value)
    fun setMuted(value: Boolean) = put(MUTED, value)

    private fun put(key: Preferences.Key<Boolean>, value: Boolean) {
        scope.launch { context.globalDataStore.edit { it[key] = value } }
    }

    private companion object {
        val USE_FAHRENHEIT = booleanPreferencesKey("USE_FAHRENHEIT")
        val VIBRATION_ALERT = booleanPreferencesKey("VIBRATION_ALERT")
        val SHOW_SIMULATED_METER = booleanPreferencesKey("SHOW_SIMULATED_METER")
        val SHOW_ALL_BLE_DEVICES = booleanPreferencesKey("SHOW_ALL_BLE_DEVICES")
        val MUTED = booleanPreferencesKey("MUTED")
    }
}
