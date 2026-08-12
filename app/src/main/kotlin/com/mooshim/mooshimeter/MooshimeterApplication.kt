package com.mooshim.mooshimeter

import android.app.Application
import android.util.Log
import com.mooshim.meter.protocol.MeterLog
import com.mooshim.mooshimeter.device.MeterRepository
import com.mooshim.mooshimeter.prefs.GlobalPreferences
import com.mooshim.mooshimeter.prefs.MeterPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Owns the meter repository for the life of the process.
 *
 * The Java kept connections in a static map on an Activity subclass, which is why the meter
 * screen was littered with null checks. Application-scoped ownership makes rotation and
 * back-stack navigation uneventful.
 */
class MooshimeterApplication : Application() {

    /** Outlives every screen; cancelled only with the process. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val globalPreferences: GlobalPreferences by lazy { GlobalPreferences(this, appScope) }

    val repository: MeterRepository by lazy {
        MeterRepository(
            context = this,
            appScope = appScope,
            globalPreferences = globalPreferences,
            meterPreferences = MeterPreferencesStore(this, appScope, globalPreferences),
        )
    }

    override fun onCreate() {
        super.onCreate()
        // :protocol cannot see android.util.Log, so it logs through this seam.
        MeterLog.current = object : MeterLog {
            override fun d(tag: String, message: String) { Log.d(tag, message) }
            override fun w(tag: String, message: String) { Log.w(tag, message) }
            override fun e(tag: String, message: String, error: Throwable?) {
                Log.e(tag, message, error)
            }
        }
    }
}
