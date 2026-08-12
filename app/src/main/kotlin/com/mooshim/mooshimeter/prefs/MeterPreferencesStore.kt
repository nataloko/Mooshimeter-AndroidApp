package com.mooshim.mooshimeter.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStoreFile
import com.mooshim.meter.device.Channel
import com.mooshim.meter.device.MeterPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Per-meter settings, one DataStore file per MAC.
 *
 * Ported from legacy-app BLEDeviceBase.java:115-147, which prefixed keys with the address inside
 * one shared file. Separate files mean forgetting a meter is deleting a file, and no key can
 * collide with another meter's.
 *
 * DataStore requires exactly one instance per file for the whole process, so instances are
 * cached here and nowhere else. `SKIP_UPGRADE` is dropped along with the firmware updater.
 */
class MeterPreferencesStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val global: GlobalPreferences,
) {
    private val stores = mutableMapOf<String, DataStore<Preferences>>()
    private val states = mutableMapOf<String, StateFlow<MeterPreferences>>()

    @Synchronized
    private fun storeFor(address: String): DataStore<Preferences> = stores.getOrPut(address) {
        val safe = address.replace(':', '-')
        PreferenceDataStoreFactory.create {
            context.preferencesDataStoreFile("meter-$safe")
        }
    }

    /**
     * The combined view the device layer reads on the sample path.
     *
     * Temperature units are global; the auto-range flags are per meter.
     */
    @Synchronized
    fun state(address: String): StateFlow<MeterPreferences> = states.getOrPut(address) {
        combine(storeFor(address).data, global.state) { prefs, globalPrefs ->
            MeterPreferences(
                useFahrenheit = globalPrefs.useFahrenheit,
                autoRange = mapOf(
                    Channel.CH1 to (prefs[CH1_AUTO] ?: true),
                    Channel.CH2 to (prefs[CH2_AUTO] ?: true),
                ),
                autoRate = prefs[RATE_AUTO] ?: true,
                autoDepth = prefs[DEPTH_AUTO] ?: true,
            )
        }.stateIn(scope, SharingStarted.Eagerly, MeterPreferences())
    }

    fun setAutoRange(address: String, channel: Channel, auto: Boolean) {
        val key = if (channel == Channel.CH1) CH1_AUTO else CH2_AUTO
        scope.launch { storeFor(address).edit { it[key] = auto } }
    }

    fun setAutoRate(address: String, auto: Boolean) {
        scope.launch { storeFor(address).edit { it[RATE_AUTO] = auto } }
    }

    fun setAutoDepth(address: String, auto: Boolean) {
        scope.launch { storeFor(address).edit { it[DEPTH_AUTO] = auto } }
    }

    private companion object {
        val CH1_AUTO = booleanPreferencesKey("CH1_AUTO")
        val CH2_AUTO = booleanPreferencesKey("CH2_AUTO")
        val RATE_AUTO = booleanPreferencesKey("RATE_AUTO")
        val DEPTH_AUTO = booleanPreferencesKey("DEPTH_AUTO")
    }
}
